import json
from unittest import mock

from django.test import SimpleTestCase, override_settings

from aigw import views
from aigw.redact import redact

URL = "/v1/complete"
H = {"HTTP_X_GATEWAY_TOKEN": "s3cret", "HTTP_X_CALLER": "backend"}


def post(client, body, headers=H):
    return client.post(URL, data=json.dumps(body), content_type="application/json", **headers)


@override_settings(GATEWAY_TOKEN="s3cret", GROQ_API_KEY="gsk_test", ALLOWED_MODELS=["m1"], RATE_LIMIT_PER_MIN=3,
                   MAX_INPUT_CHARS=200, MAX_OUTPUT_TOKENS=100)
class GatewayTests(SimpleTestCase):
    def setUp(self):
        views._calls.clear()

    def test_refuses_without_or_with_wrong_token(self):
        self.assertEqual(post(self.client, {"question": "q"}, {}).status_code, 401)
        self.assertEqual(post(self.client, {"question": "q"}, {"HTTP_X_GATEWAY_TOKEN": "bad"}).status_code, 401)

    @override_settings(GATEWAY_TOKEN="")
    def test_gateway_without_configured_token_is_closed(self):
        self.assertEqual(post(self.client, {"question": "q"}, {"HTTP_X_GATEWAY_TOKEN": ""}).status_code, 401)

    @override_settings(GROQ_API_KEY="")
    def test_not_configured_when_key_missing(self):
        self.assertEqual(post(self.client, {"question": "q"}).status_code, 503)

    def test_invalid_and_oversized_requests(self):
        self.assertEqual(post(self.client, {"context": "x"}).status_code, 400)
        self.assertEqual(post(self.client, {"question": "q" * 500}).status_code, 413)

    def test_model_outside_allowlist_is_refused(self):
        self.assertEqual(post(self.client, {"question": "q", "model": "other"}).status_code, 400)

    def test_secrets_are_masked_before_leaving_and_key_is_not_in_the_body(self):
        sent = {}

        def fake(model, messages, max_tokens):
            sent.update(model=model, messages=messages, max_tokens=max_tokens)
            return "ok"

        with mock.patch.object(views, "_call_groq", fake):
            r = post(self.client, {"question": "pod 10.1.2.3 mail a@b.fr", "context": "password=hunter2",
                                   "max_tokens": 9999})
        self.assertEqual(r.status_code, 200)
        text = json.dumps(sent["messages"])
        for leaked in ("10.1.2.3", "a@b.fr", "hunter2", "gsk_test"):
            self.assertNotIn(leaked, text)
        self.assertEqual(sent["max_tokens"], 100, "plafond imposé par la passerelle")
        self.assertEqual(r.json()["redactions"]["ipv4"], 1)

    def test_upstream_failure_gives_503_without_details(self):
        with mock.patch.object(views, "_call_groq", side_effect=OSError("boom gsk_test")):
            r = post(self.client, {"question": "q"})
        self.assertEqual(r.status_code, 503)
        self.assertNotIn("gsk_test", r.content.decode())

    def test_rate_limit(self):
        with mock.patch.object(views, "_call_groq", return_value="ok"):
            codes = [post(self.client, {"question": "q"}).status_code for _ in range(4)]
        self.assertEqual(codes, [200, 200, 200, 429])

    def test_healthz_does_not_reveal_the_key(self):
        r = self.client.get("/healthz")
        self.assertEqual(r.status_code, 200)
        self.assertNotIn("gsk_test", r.content.decode())


class RedactTests(SimpleTestCase):
    def test_masks_each_category(self):
        t, c = redact("Authorization: Bearer abcdefghijklmnop1234 token=abc123 "
                      "jwt eyJhbGciOiJIUzI1NiJ9.eyJzdWIiOiIxMjM0NTY3ODkwIn0.SflKxwRJSMeKKF2QT4fwpMeJf36POk6yJV host 192.168.148.153 x@y.org "
                      "AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA")
        for name in ("bearer", "secret_kv", "jwt", "ipv4", "email", "long_secret"):
            self.assertIn(name, c)
        self.assertNotIn("192.168.148.153", t)

    def test_plain_text_is_untouched(self):
        t, c = redact("Le pod redémarre en boucle (CrashLoopBackOff).")
        self.assertEqual(c, {})
        self.assertIn("CrashLoopBackOff", t)


@override_settings(GATEWAY_TOKEN="s3cret", GROQ_API_KEY="gsk_test", ALLOWED_MODELS=["m1"])
class CallerSanitizingTests(SimpleTestCase):
    def test_caller_header_cannot_inject_log_lines(self):
        views._calls.clear()
        headers = {"HTTP_X_GATEWAY_TOKEN": "s3cret", "HTTP_X_CALLER": "evil\nFAKE LOG LINE"}
        with mock.patch.object(views, "_call_groq", return_value="ok"):
            with self.assertLogs("aigw.audit", level="INFO") as logs:
                post(self.client, {"question": "q"}, headers)
        self.assertEqual(len(logs.output), 1)
        self.assertNotIn("\n", logs.records[0].getMessage())
        self.assertIn("evil_FAKE_LOG_LINE", logs.records[0].getMessage())


OPENAI_URL = "/v1/chat/completions"
BEARER = {"HTTP_AUTHORIZATION": "Bearer s3cret"}


def post_openai(client, body, headers=BEARER):
    return client.post(OPENAI_URL, data=json.dumps(body), content_type="application/json", **headers)


@override_settings(GATEWAY_TOKEN="s3cret", GROQ_API_KEY="gsk_test", ALLOWED_MODELS=["m1"], RATE_LIMIT_PER_MIN=100,
                   MAX_INPUT_CHARS=300, MAX_OUTPUT_TOKENS=50)
class OpenAiEndpointTests(SimpleTestCase):
    def setUp(self):
        views._calls.clear()

    def test_requires_a_bearer_token(self):
        self.assertEqual(post_openai(self.client, {"messages": [{"role": "user", "content": "x"}]}, {}).status_code, 401)
        bad = {"HTTP_AUTHORIZATION": "Bearer nope"}
        self.assertEqual(post_openai(self.client, {"messages": [{"role": "user", "content": "x"}]}, bad).status_code, 401)

    def test_validation_errors(self):
        self.assertEqual(post_openai(self.client, {}).status_code, 400)
        self.assertEqual(post_openai(self.client, {"messages": []}).status_code, 400)
        self.assertEqual(post_openai(self.client, {"messages": [{"role": "tool", "content": "x"}]}).status_code, 400)
        self.assertEqual(post_openai(self.client, {"model": "other", "messages": [{"role": "user", "content": "x"}]}).status_code, 400)
        self.assertEqual(post_openai(self.client, {"messages": [{"role": "user", "content": "x" * 400}]}).status_code, 413)

    def test_masks_every_message_filters_parameters_and_returns_the_upstream_json(self):
        sent = {}

        def fake(payload):
            sent.update(payload)
            return {"choices": [{"message": {"content": "reponse"}}]}

        body = {"model": "m1", "temperature": 0.1, "max_tokens": 9999, "reasoning_effort": "low", "stream": True,
                "messages": [{"role": "system", "content": "host 10.0.0.9"},
                             {"role": "user", "content": "mail a@b.fr password=hunter2"}]}
        with mock.patch.object(views, "_post_groq", fake):
            r = post_openai(self.client, body)
        self.assertEqual(r.status_code, 200)
        self.assertEqual(r.json()["choices"][0]["message"]["content"], "reponse")
        text = json.dumps(sent)
        for leaked in ("10.0.0.9", "a@b.fr", "hunter2"):
            self.assertNotIn(leaked, text)
        self.assertNotIn("stream", sent, "paramètres hors liste blanche ignorés")
        self.assertEqual(sent["max_completion_tokens"], 50)
        self.assertEqual(sent["reasoning_effort"], "low")

    def test_upstream_errors_are_mapped(self):
        import urllib.error
        for code, expected in ((429, 429), (500, 502)):
            err = urllib.error.HTTPError("u", code, "x", {}, None)
            with mock.patch.object(views, "_post_groq", side_effect=err):
                r = post_openai(self.client, {"messages": [{"role": "user", "content": "x"}]})
            self.assertEqual(r.status_code, expected)
        with mock.patch.object(views, "_post_groq", side_effect=OSError("down gsk_test")):
            r = post_openai(self.client, {"messages": [{"role": "user", "content": "x"}]})
        self.assertEqual(r.status_code, 503)
        self.assertNotIn("gsk_test", r.content.decode())

    @override_settings(GROQ_API_KEY="")
    def test_not_configured_without_the_groq_key(self):
        self.assertEqual(post_openai(self.client, {"messages": [{"role": "user", "content": "x"}]}).status_code, 503)


from aigw.pseudo import Pseudonymizer  # noqa: E402


class PseudonymizerTests(SimpleTestCase):
    def test_replaces_nodes_pods_domains_and_terms_with_stable_aliases(self):
        p = Pseudonymizer(["helios"])
        out = p.apply("HELIOS: k8s-worker1 et k8s-worker1, pod backend-646564c944-kq7qc, "
                      "svc ai-gateway.pfe.svc.cluster.local")
        for leaked in ("HELIOS", "k8s-worker1", "646564c944", "cluster.local"):
            self.assertNotIn(leaked, out)
        self.assertEqual(out.count("ENT_1"), 2, "k8s-worker1 cité deux fois : même alias")
        self.assertEqual(p.count, 4)

    def test_same_name_gets_the_same_alias_across_calls(self):
        p = Pseudonymizer([])
        a, b = p.apply("k8s-master"), p.apply("encore k8s-master")
        self.assertEqual(a, "ENT_1")
        self.assertTrue(b.endswith("ENT_1"))

    def test_restore_puts_the_real_names_back_and_does_not_confuse_ent_1_with_ent_10(self):
        p = Pseudonymizer([])
        names = [f"k8s-n{i}" for i in range(1, 12)]
        masked = p.apply(" ".join(names))
        self.assertEqual(p.restore(masked), " ".join(names))

    def test_plain_text_and_empty_terms_are_untouched(self):
        p = Pseudonymizer(["", " "])
        self.assertEqual(p.apply("Le pod redémarre"), "Le pod redémarre")
        self.assertEqual(p.count, 0)


@override_settings(GATEWAY_TOKEN="s3cret", GROQ_API_KEY="gsk_test", ALLOWED_MODELS=["m1"], RATE_LIMIT_PER_MIN=100,
                   MAX_INPUT_CHARS=2000, MAX_OUTPUT_TOKENS=50, SENSITIVE_TERMS=["helios"])
class PseudonymizationEndpointTests(SimpleTestCase):
    def setUp(self):
        views._calls.clear()

    def test_names_never_reach_groq_and_come_back_in_the_answer(self):
        sent = {}

        def fake(payload):
            sent.update(payload)
            return {"choices": [{"message": {"content": "Redémarrer ENT_2 sur ENT_1 puis vérifier."}}]}

        body = {"model": "m1", "messages": [{"role": "user", "content": "helios : k8s-worker1 en panne"}]}
        with mock.patch.object(views, "_post_groq", fake):
            r = post_openai(self.client, body)
        text = json.dumps(sent)
        self.assertNotIn("k8s-worker1", text)
        self.assertNotIn("helios", text.lower())
        answer = r.json()["choices"][0]["message"]["content"]
        self.assertIn("k8s-worker1", answer)
        self.assertNotIn("ENT_", answer)

    def test_the_complete_route_is_pseudonymized_too(self):
        sent = {}

        def fake(model, messages, max_tokens):
            sent["m"] = json.dumps(messages)
            return "ok ENT_1"

        with mock.patch.object(views, "_call_groq", fake):
            r = post(self.client, {"question": "état de k8s-master ?"})
        self.assertNotIn("k8s-master", sent["m"])
        self.assertEqual(r.json()["answer"], "ok k8s-master")

    @override_settings(BLOCK_ON_SECRETS=True)
    def test_strict_mode_refuses_a_request_containing_a_secret(self):
        with mock.patch.object(views, "_post_groq") as groq:
            r = post_openai(self.client, {"messages": [{"role": "user", "content": "password=hunter2"}]})
        self.assertEqual(r.status_code, 422)
        groq.assert_not_called()
        r2 = post(self.client, {"question": "token=abc123"})
        self.assertEqual(r2.status_code, 422)

    def test_default_mode_masks_the_secret_and_still_answers(self):
        with mock.patch.object(views, "_post_groq", return_value={"choices": []}):
            r = post_openai(self.client, {"messages": [{"role": "user", "content": "password=hunter2"}]})
        self.assertEqual(r.status_code, 200)


class SensitiveTermsFromEnvTests(SimpleTestCase):
    def test_extra_terms_are_added_to_defaults(self):
        import importlib, os
        from unittest import mock
        from aigw import settings as s
        with mock.patch.dict(os.environ, {"SENSITIVE_TERMS": " ClientX , ,TeamY "}):
            s = importlib.reload(s)
            self.assertEqual(s.SENSITIVE_TERMS, ["helios", "orange", "esprit", "pfe", "ClientX", "TeamY"])
        importlib.reload(s)
