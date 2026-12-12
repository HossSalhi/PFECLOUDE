package com.orange.pfe.backend.controller;

import com.orange.pfe.backend.config.AppSecurityProperties;
import com.orange.pfe.backend.dto.auth.ChangeEmailRequest;
import com.orange.pfe.backend.dto.auth.ChangePasswordRequest;
import com.orange.pfe.backend.dto.auth.ForgotPasswordRequest;
import com.orange.pfe.backend.dto.auth.LoginRequest;
import com.orange.pfe.backend.dto.auth.LoginResponse;
import com.orange.pfe.backend.dto.auth.RegisterRequest;
import com.orange.pfe.backend.dto.auth.ResetPasswordRequest;
import com.orange.pfe.backend.dto.auth.TotpVerifyRequest;
import com.orange.pfe.backend.model.user.AppUser;
import com.orange.pfe.backend.model.user.UserRole;
import com.orange.pfe.backend.repository.AppUserRepository;
import com.orange.pfe.backend.service.JwtService;
import com.orange.pfe.backend.service.TotpService;
import com.orange.pfe.backend.service.UserAuthEmailService;
import com.orange.pfe.backend.service.UserService;
import com.orange.pfe.backend.service.audit.AuditTrailService;
import jakarta.servlet.http.HttpServletRequest;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.authentication.AuthenticationManager;
import org.springframework.security.authentication.BadCredentialsException;
import org.springframework.security.authentication.DisabledException;
import org.springframework.security.authentication.LockedException;
import org.springframework.security.crypto.password.PasswordEncoder;

import java.time.LocalDateTime;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;

/**
 * Authentification : connexion, double facteur, jetons, inscription, activation et réinitialisation du mot de passe.
 * Le contrôleur est testé comme un objet ordinaire (sans contexte Spring) : toutes les dépendances sont simulées.
 */
@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class AuthControllerTest {

    @Mock AuthenticationManager authManager;
    @Mock JwtService jwt;
    @Mock TotpService totp;
    @Mock UserService userService;
    @Mock AppUserRepository users;
    @Mock AppSecurityProperties props;
    @Mock PasswordEncoder encoder;
    @Mock UserAuthEmailService mails;
    @Mock AuditTrailService audit;
    @Mock HttpServletRequest http;

    private AuthController controller;

    @BeforeEach
    void setUp() {
        controller = new AuthController(authManager, jwt, totp, userService, users, props, encoder, mails, audit);
        when(props.getMaxFailedAttempts()).thenReturn(3);
        when(props.getLockDurationMinutes()).thenReturn(15);
        when(http.getRemoteAddr()).thenReturn("192.0.2.9");
        when(jwt.generateAccessToken(any())).thenReturn("ACCESS");
        when(jwt.generateRefreshToken(any())).thenReturn("REFRESH");
        when(jwt.generateTempToken(any())).thenReturn("TEMP");
    }

    private static AppUser user(String name) {
        AppUser u = new AppUser();
        u.setUsername(name);
        u.setEmail(name + "@example.org");
        u.setFirstName("Prénom");
        u.setLastName("Nom");
        u.setRole(UserRole.USER);
        u.setEnabled(true);
        return u;
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> body(ResponseEntity<?> r) {
        return (Map<String, Object>) r.getBody();
    }

    private ResponseEntity<?> login(String name) {
        return controller.login(new LoginRequest(name, "secret"), http);
    }

    // ───────────────────────────── connexion ─────────────────────────────

    @Test
    void loginWithoutTwoFactorIssuesTokensAndResetsFailureState() {
        AppUser u = user("alice");
        u.setFailedAttempts(2);
        u.setLockedUntil(LocalDateTime.now().minusMinutes(1));
        when(users.findByUsername("alice")).thenReturn(Optional.of(u));
        when(http.getHeader("X-Forwarded-For")).thenReturn("10.0.0.1, 10.0.0.2");

        ResponseEntity<?> r = login("alice");

        assertEquals(HttpStatus.OK, r.getStatusCode());
        LoginResponse lr = (LoginResponse) r.getBody();
        assertFalse(lr.requires2fa());
        assertEquals("ACCESS", lr.accessToken());
        assertEquals("REFRESH", lr.refreshToken());
        assertEquals("USER", lr.role());
        assertEquals(0, u.getFailedAttempts());
        assertNull(u.getLockedUntil());
        assertEquals("10.0.0.1", u.getLastLoginIp(), "première adresse de X-Forwarded-For");
        assertNotNull(u.getLastLoginAt());
        verify(users).save(u);
        verify(audit).recordQuietly(any());
    }

    @Test
    void loginFallsBackToTheRemoteAddressWhenNoForwardedHeader() {
        AppUser u = user("alice");
        when(users.findByUsername("alice")).thenReturn(Optional.of(u));
        when(http.getHeader("X-Forwarded-For")).thenReturn("  ");
        login("alice");
        assertEquals("192.0.2.9", u.getLastLoginIp());
    }

    @Test
    void loginRequiresTwoFactorWhenForced() {
        AppUser u = user("bob");
        u.setTwoFactorEnabled(true);
        u.setTwoFactorSecret("SECRET");
        u.setForce2faOnNextLogin(true);
        u.setLast2faVerifiedAt(LocalDateTime.now());
        when(users.findByUsername("bob")).thenReturn(Optional.of(u));
        when(totp.generateQrCodeDataUri("bob", "SECRET")).thenReturn("data:qr");

        LoginResponse lr = (LoginResponse) login("bob").getBody();

        assertTrue(lr.requires2fa());
        assertEquals("TEMP", lr.tempToken());
        assertEquals("data:qr", lr.qrCodeDataUri());
        assertNull(lr.accessToken(), "aucun jeton réel avant la validation du code");
        verify(jwt, never()).generateAccessToken(any());
    }

    @Test
    void loginRequiresTwoFactorWhenNeverVerifiedOrOlderThanFourteenDays() {
        AppUser never = user("never");
        never.setTwoFactorEnabled(true);
        never.setTwoFactorSecret("S");
        when(users.findByUsername("never")).thenReturn(Optional.of(never));
        assertTrue(((LoginResponse) login("never").getBody()).requires2fa());

        AppUser old = user("old");
        old.setTwoFactorEnabled(true);
        old.setTwoFactorSecret("S");
        old.setLast2faVerifiedAt(LocalDateTime.now().minusDays(15));
        when(users.findByUsername("old")).thenReturn(Optional.of(old));
        assertTrue(((LoginResponse) login("old").getBody()).requires2fa());
    }

    @Test
    void loginSkipsTwoFactorWhenVerifiedWithinFourteenDays() {
        AppUser u = user("carol");
        u.setTwoFactorEnabled(true);
        u.setTwoFactorSecret("S");
        u.setLast2faVerifiedAt(LocalDateTime.now().minusDays(1));
        when(users.findByUsername("carol")).thenReturn(Optional.of(u));

        LoginResponse lr = (LoginResponse) login("carol").getBody();

        assertFalse(lr.requires2fa());
        assertEquals("ACCESS", lr.accessToken());
        verify(totp, never()).generateQrCodeDataUri(any(), any());
    }

    @Test
    void loginRefusesADisabledAccountAndAuditsIt() {
        when(authManager.authenticate(any())).thenThrow(new DisabledException("off"));
        ResponseEntity<?> r = login("dan");
        assertEquals(HttpStatus.UNAUTHORIZED, r.getStatusCode());
        assertEquals("Account is disabled", body(r).get("error"));
        verify(audit).recordQuietly(any());
        verifyNoInteractions(jwt);
    }

    @Test
    void loginRefusesALockedAccount() {
        when(authManager.authenticate(any())).thenThrow(new LockedException("locked"));
        ResponseEntity<?> r = login("erin");
        assertEquals(HttpStatus.UNAUTHORIZED, r.getStatusCode());
        assertEquals("Account is locked", body(r).get("error"));
    }

    @Test
    void badCredentialsIncrementTheCounterWithoutLockingBelowTheThreshold() {
        AppUser u = user("fred");
        u.setFailedAttempts(0);
        when(authManager.authenticate(any())).thenThrow(new BadCredentialsException("bad"));
        when(users.findByUsername("fred")).thenReturn(Optional.of(u));

        ResponseEntity<?> r = login("fred");

        assertEquals(HttpStatus.UNAUTHORIZED, r.getStatusCode());
        assertEquals("Invalid username or password", body(r).get("error"));
        verify(users).incrementFailedAttempts(any());
        assertNull(u.getLockedUntil());
        verify(users, never()).save(any());
    }

    @Test
    void badCredentialsLockTheAccountWhenTheThresholdIsReached() {
        AppUser u = user("gina");
        u.setFailedAttempts(2);
        when(authManager.authenticate(any())).thenThrow(new BadCredentialsException("bad"));
        when(users.findByUsername("gina")).thenReturn(Optional.of(u));

        login("gina");

        assertNotNull(u.getLockedUntil());
        assertTrue(u.getLockedUntil().isAfter(LocalDateTime.now().plusMinutes(14)), "verrouillage de 15 minutes");
        verify(users).save(u);
    }

    @Test
    void badCredentialsForAnUnknownUserLeakNothingAndCountNothing() {
        when(authManager.authenticate(any())).thenThrow(new BadCredentialsException("bad"));
        when(users.findByUsername("ghost")).thenReturn(Optional.empty());

        ResponseEntity<?> r = login("ghost");

        assertEquals("Invalid username or password", body(r).get("error"));
        verify(users, never()).incrementFailedAttempts(any());
    }

    // ───────────────────────────── double facteur ─────────────────────────────

    private TotpVerifyRequest verifyRequest() {
        return new TotpVerifyRequest("TEMP", "123456");
    }

    @Test
    void verify2faRejectsAnInvalidTempToken() {
        when(jwt.isTokenValid("TEMP")).thenReturn(false);
        ResponseEntity<?> r = controller.verify2fa(verifyRequest());
        assertEquals(HttpStatus.UNAUTHORIZED, r.getStatusCode());
        assertEquals("Temp token is invalid or expired", body(r).get("error"));
    }

    @Test
    void verify2faRejectsATokenOfTheWrongType() {
        when(jwt.isTokenValid("TEMP")).thenReturn(true);
        when(jwt.extractTokenType("TEMP")).thenReturn("access");
        ResponseEntity<?> r = controller.verify2fa(verifyRequest());
        assertEquals("Token is not a 2FA pending token", body(r).get("error"));
        verifyNoInteractions(users);
    }

    @Test
    void verify2faRejectsAnUnknownOrDisabledAccount() {
        when(jwt.isTokenValid("TEMP")).thenReturn(true);
        when(jwt.extractTokenType("TEMP")).thenReturn("2fa-pending");
        when(jwt.extractUsername("TEMP")).thenReturn("hank");
        when(users.findByUsername("hank")).thenReturn(Optional.empty());
        assertEquals("Account unavailable", body(controller.verify2fa(verifyRequest())).get("error"));

        AppUser off = user("hank");
        off.setEnabled(false);
        when(users.findByUsername("hank")).thenReturn(Optional.of(off));
        assertEquals("Account unavailable", body(controller.verify2fa(verifyRequest())).get("error"));
    }

    @Test
    void verify2faRejectsAWrongCodeWithoutConsumingTheToken() {
        AppUser u = user("ivy");
        u.setTwoFactorSecret("S");
        when(jwt.isTokenValid("TEMP")).thenReturn(true);
        when(jwt.extractTokenType("TEMP")).thenReturn("2fa-pending");
        when(jwt.extractUsername("TEMP")).thenReturn("ivy");
        when(users.findByUsername("ivy")).thenReturn(Optional.of(u));
        when(totp.verifyCode("S", "123456")).thenReturn(false);

        ResponseEntity<?> r = controller.verify2fa(verifyRequest());

        assertEquals(HttpStatus.UNAUTHORIZED, r.getStatusCode());
        assertEquals("Invalid TOTP code", body(r).get("error"));
        verify(jwt, never()).revokeToken(any(), any());
        verify(audit).recordQuietly(any());
    }

    @Test
    void verify2faWithAValidCodeRevokesTheTempTokenAndIssuesRealTokens() {
        AppUser u = user("jack");
        u.setTwoFactorSecret("S");
        u.setForce2faOnNextLogin(true);
        when(jwt.isTokenValid("TEMP")).thenReturn(true);
        when(jwt.extractTokenType("TEMP")).thenReturn("2fa-pending");
        when(jwt.extractUsername("TEMP")).thenReturn("jack");
        when(users.findByUsername("jack")).thenReturn(Optional.of(u));
        when(totp.verifyCode("S", "123456")).thenReturn(true);

        LoginResponse lr = (LoginResponse) controller.verify2fa(verifyRequest()).getBody();

        assertEquals("ACCESS", lr.accessToken());
        verify(jwt).revokeToken("TEMP", "jack");
        assertFalse(u.isForce2faOnNextLogin());
        assertNotNull(u.getLast2faVerifiedAt());
        verify(users).save(u);
    }

    // ───────────────────────────── profil, déconnexion, jetons ─────────────────────────────

    @Test
    void meRequiresAnAuthenticatedUser() {
        assertEquals(HttpStatus.UNAUTHORIZED, controller.me(null).getStatusCode());
        assertEquals(HttpStatus.OK, controller.me(user("kim")).getStatusCode());
    }

    @Test
    void logoutRevokesTheBearerToken() {
        when(http.getHeader("Authorization")).thenReturn("Bearer abc.def");
        ResponseEntity<Void> r = controller.logout(http, user("lea"));
        assertEquals(HttpStatus.NO_CONTENT, r.getStatusCode());
        verify(jwt).revokeToken("abc.def", "lea");
    }

    @Test
    void logoutWithoutBearerHeaderRevokesNothing() {
        when(http.getHeader("Authorization")).thenReturn(null);
        assertEquals(HttpStatus.NO_CONTENT, controller.logout(http, user("lea")).getStatusCode());
        verify(jwt, never()).revokeToken(any(), any());
    }

    @Test
    void logoutOfAnUnknownUserIsRecordedAsUnknown() {
        when(http.getHeader("Authorization")).thenReturn("Bearer xyz");
        controller.logout(http, null);
        verify(jwt).revokeToken("xyz", "unknown");
    }

    @Test
    void refreshRequiresABearerToken() {
        when(http.getHeader("Authorization")).thenReturn(null);
        assertEquals("Missing refresh token", body(controller.refresh(http)).get("error"));
        when(http.getHeader("Authorization")).thenReturn("Basic abc");
        assertEquals("Missing refresh token", body(controller.refresh(http)).get("error"));
    }

    @Test
    void refreshRejectsInvalidAndWrongTypeTokens() {
        when(http.getHeader("Authorization")).thenReturn("Bearer R");
        when(jwt.isTokenValid("R")).thenReturn(false);
        assertEquals("Refresh token invalid or expired", body(controller.refresh(http)).get("error"));

        when(jwt.isTokenValid("R")).thenReturn(true);
        when(jwt.extractTokenType("R")).thenReturn("access");
        assertEquals("Not a refresh token", body(controller.refresh(http)).get("error"));
    }

    @Test
    void refreshRejectsAnUnavailableAccountAndIssuesAnAccessTokenOtherwise() {
        when(http.getHeader("Authorization")).thenReturn("Bearer R");
        when(jwt.isTokenValid("R")).thenReturn(true);
        when(jwt.extractTokenType("R")).thenReturn("refresh");
        when(jwt.extractUsername("R")).thenReturn("max");
        when(users.findByUsername("max")).thenReturn(Optional.empty());
        assertEquals("Account unavailable", body(controller.refresh(http)).get("error"));

        AppUser off = user("max");
        off.setEnabled(false);
        when(users.findByUsername("max")).thenReturn(Optional.of(off));
        assertEquals("Account unavailable", body(controller.refresh(http)).get("error"));

        when(users.findByUsername("max")).thenReturn(Optional.of(user("max")));
        ResponseEntity<?> ok = controller.refresh(http);
        assertEquals(HttpStatus.OK, ok.getStatusCode());
        assertEquals("ACCESS", body(ok).get("accessToken"));
    }

    // ───────────────────────────── mot de passe et e-mail ─────────────────────────────

    @Test
    void changePasswordRequiresAnAuthenticatedUser() {
        assertEquals(HttpStatus.UNAUTHORIZED,
                controller.changePassword(new ChangePasswordRequest("old", "newpassword"), null).getStatusCode());
        verifyNoInteractions(userService);
    }

    @Test
    void changePasswordSucceedsOrReportsTheServiceError() {
        AppUser u = user("nora");
        ResponseEntity<?> ok = controller.changePassword(new ChangePasswordRequest("old", "newpassword"), u);
        assertEquals(HttpStatus.OK, ok.getStatusCode());
        verify(userService).changePassword(u, "old", "newpassword");

        doThrow(new IllegalArgumentException("Mot de passe actuel incorrect"))
                .when(userService).changePassword(u, "wrong", "newpassword");
        ResponseEntity<?> ko = controller.changePassword(new ChangePasswordRequest("wrong", "newpassword"), u);
        assertEquals(HttpStatus.BAD_REQUEST, ko.getStatusCode());
        assertEquals("Mot de passe actuel incorrect", body(ko).get("error"));
    }

    @Test
    void changeEmailRequiresAnAuthenticatedUserAndReportsErrors() {
        assertEquals(HttpStatus.UNAUTHORIZED,
                controller.changeEmail(new ChangeEmailRequest("pw", "x@example.org"), null).getStatusCode());

        AppUser u = user("omar");
        ResponseEntity<?> ok = controller.changeEmail(new ChangeEmailRequest("pw", "new@example.org"), u);
        assertEquals("new@example.org", body(ok).get("newEmail"));
        verify(userService).changeEmail(u, "pw", "new@example.org");

        doThrow(new IllegalArgumentException("déjà utilisé")).when(userService).changeEmail(u, "pw", "dup@example.org");
        ResponseEntity<?> ko = controller.changeEmail(new ChangeEmailRequest("pw", "dup@example.org"), u);
        assertEquals(HttpStatus.BAD_REQUEST, ko.getStatusCode());
    }

    // ───────────────────────────── inscription et activation ─────────────────────────────

    private static RegisterRequest registerRequest() {
        return new RegisterRequest("pat", "pat@example.org", "password1", "Pat", "Durand");
    }

    @Test
    void registerRefusesAnExistingUsernameOrEmail() {
        when(users.existsByUsername("pat")).thenReturn(true);
        assertEquals("Username already taken", body(controller.register(registerRequest())).get("error"));

        when(users.existsByUsername("pat")).thenReturn(false);
        when(users.existsByEmail("pat@example.org")).thenReturn(true);
        assertEquals("Email already registered", body(controller.register(registerRequest())).get("error"));
        verify(users, never()).save(any());
    }

    @Test
    void registerCreatesADisabledUserWithAHashedPasswordAndSendsTheActivationMail() {
        when(encoder.encode("password1")).thenReturn("HASH");

        ResponseEntity<?> r = controller.register(registerRequest());

        assertEquals(HttpStatus.CREATED, r.getStatusCode());
        ArgumentCaptor<AppUser> saved = ArgumentCaptor.forClass(AppUser.class);
        verify(users).save(saved.capture());
        AppUser u = saved.getValue();
        assertFalse(u.isEnabled(), "un compte neuf n'est actif qu'après activation");
        assertEquals(UserRole.USER, u.getRole());
        assertEquals("HASH", u.getPassword(), "le mot de passe n'est jamais stocké en clair");
        assertNotNull(u.getActivationToken());
        verify(mails).sendActivationEmail("pat@example.org", "pat", "Pat", u.getActivationToken());
    }

    @Test
    void activateRefusesAnUnknownToken() {
        when(users.findByActivationToken("bad")).thenReturn(Optional.empty());
        assertEquals(HttpStatus.BAD_REQUEST, controller.activate("bad").getStatusCode());
        verify(mails, never()).sendWelcomeEmail(any(), any(), any());
    }

    @Test
    void activateEnablesTheAccountAndForcesTwoFactorSetup() {
        AppUser u = user("quinn");
        u.setEnabled(false);
        u.setActivationToken("tok");
        when(users.findByActivationToken("tok")).thenReturn(Optional.of(u));
        when(totp.generateSecret()).thenReturn("NEWSECRET");

        assertEquals(HttpStatus.OK, controller.activate("tok").getStatusCode());

        assertTrue(u.isEnabled());
        assertNull(u.getActivationToken(), "le jeton d'activation est à usage unique");
        assertTrue(u.isTwoFactorEnabled());
        assertEquals("NEWSECRET", u.getTwoFactorSecret());
        assertTrue(u.isForce2faOnNextLogin());
        verify(mails).sendWelcomeEmail(u.getEmail(), "quinn", "Prénom");
    }

    @Test
    void activateKeepsAnExistingTwoFactorSecret() {
        AppUser u = user("ray");
        u.setTwoFactorEnabled(true);
        u.setTwoFactorSecret("KEEP");
        when(users.findByActivationToken("tok")).thenReturn(Optional.of(u));

        controller.activate("tok");

        assertEquals("KEEP", u.getTwoFactorSecret());
        verify(totp, never()).generateSecret();
    }

    // ───────────────────────────── mot de passe oublié ─────────────────────────────

    @Test
    void forgotPasswordGivesTheSameAnswerForUnknownEmailsAndSendsNothing() {
        when(users.findByEmail("none@example.org")).thenReturn(Optional.empty());
        ResponseEntity<?> r = controller.forgotPassword(new ForgotPasswordRequest("none@example.org"));
        assertEquals(HttpStatus.OK, r.getStatusCode());
        verify(mails, never()).sendPasswordResetEmail(any(), any(), any(), any());
    }

    @Test
    void forgotPasswordIssuesAOneHourTokenForAKnownEmail() {
        AppUser u = user("sam");
        when(users.findByEmail("sam@example.org")).thenReturn(Optional.of(u));

        ResponseEntity<?> r = controller.forgotPassword(new ForgotPasswordRequest("sam@example.org"));

        assertEquals(HttpStatus.OK, r.getStatusCode());
        assertNotNull(u.getResetToken());
        assertTrue(u.getResetTokenExpiry().isAfter(LocalDateTime.now().plusMinutes(59)));
        assertTrue(u.getResetTokenExpiry().isBefore(LocalDateTime.now().plusMinutes(61)));
        verify(mails).sendPasswordResetEmail("sam@example.org", "sam", "Prénom", u.getResetToken());
    }

    @Test
    void resetPasswordRefusesUnknownMissingExpiryAndExpiredTokens() {
        when(users.findByResetToken("none")).thenReturn(Optional.empty());
        assertEquals(HttpStatus.BAD_REQUEST, controller.resetPassword(new ResetPasswordRequest("none", "password1")).getStatusCode());

        AppUser noExpiry = user("tess");
        noExpiry.setResetToken("t1");
        when(users.findByResetToken("t1")).thenReturn(Optional.of(noExpiry));
        assertEquals(HttpStatus.BAD_REQUEST, controller.resetPassword(new ResetPasswordRequest("t1", "password1")).getStatusCode());

        AppUser expired = user("tess2");
        expired.setResetToken("t2");
        expired.setResetTokenExpiry(LocalDateTime.now().minusMinutes(1));
        when(users.findByResetToken("t2")).thenReturn(Optional.of(expired));
        assertEquals(HttpStatus.BAD_REQUEST, controller.resetPassword(new ResetPasswordRequest("t2", "password1")).getStatusCode());
        verify(users, never()).save(any());
    }

    @Test
    void resetPasswordReplacesThePasswordConsumesTheTokenAndForcesTwoFactor() {
        AppUser u = user("uma");
        u.setResetToken("ok");
        u.setResetTokenExpiry(LocalDateTime.now().plusMinutes(30));
        u.setTwoFactorEnabled(true);
        when(users.findByResetToken("ok")).thenReturn(Optional.of(u));
        when(encoder.encode("newpassword")).thenReturn("NEWHASH");

        ResponseEntity<?> r = controller.resetPassword(new ResetPasswordRequest("ok", "newpassword"));

        assertEquals(HttpStatus.OK, r.getStatusCode());
        assertEquals("NEWHASH", u.getPassword());
        assertNull(u.getResetToken());
        assertNull(u.getResetTokenExpiry());
        assertTrue(u.isForce2faOnNextLogin());
        verify(users).save(u);
    }

    @Test
    void resetPasswordDoesNotForceTwoFactorWhenItIsNotEnabled() {
        AppUser u = user("vic");
        u.setResetToken("ok");
        u.setResetTokenExpiry(LocalDateTime.now().plusMinutes(30));
        when(users.findByResetToken("ok")).thenReturn(Optional.of(u));
        when(encoder.encode(anyString())).thenReturn("H");

        controller.resetPassword(new ResetPasswordRequest("ok", "newpassword"));

        assertFalse(u.isForce2faOnNextLogin());
    }
}
