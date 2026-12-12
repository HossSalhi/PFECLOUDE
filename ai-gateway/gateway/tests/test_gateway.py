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
