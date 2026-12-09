package controllers;

import com.github.benmanes.caffeine.cache.Caffeine;
import com.webauthn4j.converter.AttestationObjectConverter;
import com.webauthn4j.converter.AttestedCredentialDataConverter;
import com.webauthn4j.converter.AuthenticatorDataConverter;
import com.webauthn4j.converter.util.ObjectConverter;
import com.webauthn4j.data.attestation.AttestationObject;
import com.webauthn4j.data.attestation.authenticator.AAGUID;
import com.webauthn4j.data.attestation.authenticator.AttestedCredentialData;
import com.webauthn4j.data.attestation.authenticator.AuthenticatorData;
import com.webauthn4j.data.attestation.authenticator.EC2COSEKey;
import com.webauthn4j.data.attestation.statement.COSEAlgorithmIdentifier;
import com.webauthn4j.data.attestation.statement.NoneAttestationStatement;
import com.webauthn4j.data.client.challenge.DefaultChallenge;
import com.webauthn4j.data.extension.authenticator.RegistrationExtensionAuthenticatorOutput;
import com.webauthn4j.util.Base64UrlUtil;
import constants.Const;
import io.mangoo.cache.CacheImpl;
import io.mangoo.core.Config;
import io.mangoo.routing.Response;
import io.mangoo.routing.bindings.Request;
import models.App;
import models.User;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import services.DataService;
import utils.CacheUtils;

import java.lang.reflect.Field;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.MessageDigest;
import java.security.Signature;
import java.security.interfaces.ECPublicKey;
import java.security.spec.ECGenParameterSpec;
import java.time.Duration;
import java.util.Base64;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * A flow id authorizes only the username it was issued for, and both complete handlers accept
 * only a username the application allowlist permits.
 */
class PasskeyCompleteBindingTests {
    private static final String ORIGIN = "https://app.example";
    private static final String RP_ID = "app.example";
    private static final String ALLOWED = "allowed@example.com";
    private static final String OTHER_ALLOWED = "other@example.com";
    private static final String REJECTED = "rejected@other.org";
    private static final String FLOW_ID = "flow-issued-for-allowed";
    private static final ObjectConverter CONVERTER = new ObjectConverter();
    private static final AttestationObjectConverter ATTESTATION_CONVERTER = new AttestationObjectConverter(CONVERTER);
    private static final AuthenticatorDataConverter AUTHENTICATOR_DATA_CONVERTER = new AuthenticatorDataConverter(CONVERTER);
    private static final AttestedCredentialDataConverter CREDENTIAL_CONVERTER =
            new AttestedCredentialDataConverter(CONVERTER);

    private DataService dataService;
    private PasskeyController controller;
    private App app;

    @BeforeEach
    void setUp() throws Exception {
        Field field = CacheUtils.class.getDeclaredField("cache");
        field.setAccessible(true);
        field.set(null, new CacheImpl(Caffeine.newBuilder()
                .maximumSize(10_000)
                .expireAfterWrite(Duration.ofSeconds(60))
                .build()));

        dataService = mock(DataService.class);
        Config config = mock(Config.class);
        when(config.getString("karakal.url")).thenReturn("https://karakal.example");
        controller = new PasskeyController(dataService, config);

        app = new App("Some App");
        app.setUrl(ORIGIN);
        app.setRedirect("https://app.example/home");
        app.setEmail("example.com");
        app.setRegistration(true);
        app.setAudience(RP_ID);
        when(dataService.findApp(app.getAppId())).thenReturn(app);
        when(dataService.isRegistrationAllowed(app)).thenReturn(true);
        when(dataService.isValidNonce(eq(app), any())).thenReturn(true);
    }

    @Test
    void registerComplete_rejectsAnotherAllowedUsernameThatReusesTheFlowId() throws Exception {
        byte[] challenge = challenge();
        CacheUtils.cacheRegisterChallenge(FLOW_ID, app.getAppId(), ALLOWED, challenge);
        Ceremony ceremony = new Ceremony();

        Response response = controller.registerComplete(request(
                OTHER_ALLOWED, registrationResponse(ceremony, challenge)));

        assertEquals(400, response.getStatusCode());
        verify(dataService, never()).save(any());
        assertArrayEquals(challenge, CacheUtils.getAndRemoveRegisterChallenge(FLOW_ID, app.getAppId(), ALLOWED),
                "a rejected username must not consume the challenge issued for someone else");
    }

    @Test
    void registerComplete_rejectsADisallowedUsernameThatOwnsTheChallenge() throws Exception {
        byte[] challenge = challenge();
        CacheUtils.cacheRegisterChallenge(FLOW_ID, app.getAppId(), REJECTED, challenge);
        Ceremony ceremony = new Ceremony();

        Response response = controller.registerComplete(request(
                REJECTED, registrationResponse(ceremony, challenge)));

        assertEquals(400, response.getStatusCode());
        verify(dataService, never()).save(any());
        assertArrayEquals(challenge, CacheUtils.getAndRemoveRegisterChallenge(FLOW_ID, app.getAppId(), REJECTED));
    }

    @Test
    void registerComplete_storesAnAllowedUsernameForItsOwnChallenge() throws Exception {
        byte[] challenge = challenge();
        CacheUtils.cacheRegisterChallenge(FLOW_ID, app.getAppId(), ALLOWED, challenge);
        Ceremony ceremony = new Ceremony();

        Response response = controller.registerComplete(request(
                ALLOWED, registrationResponse(ceremony, challenge)));

        assertEquals(200, response.getStatusCode());
        verify(dataService).save(argThat(saved ->
                saved instanceof User user
                        && ALLOWED.equals(user.getUsername())
                        && app.getAppId().equals(user.getAppId())));
    }

    @Test
    void loginComplete_rejectsAnotherAllowedUserThatReusesTheFlowId() throws Exception {
        byte[] challenge = challenge();
        CacheUtils.cacheLoginChallenge(FLOW_ID, app.getAppId(), ALLOWED, challenge);
        Ceremony ceremony = new Ceremony();
        User user = existingUser(OTHER_ALLOWED, ceremony);
        when(dataService.findUser(OTHER_ALLOWED, app.getAppId())).thenReturn(user);

        Response response = controller.loginComplete(request(
                OTHER_ALLOWED, authenticationResponse(ceremony, challenge)));

        assertEquals(400, response.getStatusCode());
        verify(dataService, never()).save(any());
        assertArrayEquals(challenge, CacheUtils.getAndRemoveLoginChallenge(FLOW_ID, app.getAppId(), ALLOWED));
    }

    @Test
    void loginComplete_rejectsADisallowedUserThatOwnsTheChallenge() throws Exception {
        byte[] challenge = challenge();
        CacheUtils.cacheLoginChallenge(FLOW_ID, app.getAppId(), REJECTED, challenge);
        Ceremony ceremony = new Ceremony();
        User user = existingUser(REJECTED, ceremony);
        when(dataService.findUser(REJECTED, app.getAppId())).thenReturn(user);

        Response response = controller.loginComplete(request(
                REJECTED, authenticationResponse(ceremony, challenge)));

        assertEquals(400, response.getStatusCode());
        verify(dataService, never()).save(any());
        assertArrayEquals(challenge, CacheUtils.getAndRemoveLoginChallenge(FLOW_ID, app.getAppId(), REJECTED));
    }

    @Test
    void loginComplete_issuesAJwtForAnAllowedUserAndItsOwnChallenge() throws Exception {
        byte[] challenge = challenge();
        CacheUtils.cacheLoginChallenge(FLOW_ID, app.getAppId(), ALLOWED, challenge);
        Ceremony ceremony = new Ceremony();
        User user = existingUser(ALLOWED, ceremony);
        when(dataService.findUser(ALLOWED, app.getAppId())).thenReturn(user);

        Response response = controller.loginComplete(request(
                ALLOWED, authenticationResponse(ceremony, challenge)));

        assertEquals(200, response.getStatusCode());
        verify(dataService).save(user);
    }

    private Request request(String username, String body) {
        Request request = mock(Request.class);
        when(request.getHeader(anyString())).thenReturn(null);
        when(request.getHeader("karakal-username")).thenReturn(username);
        when(request.getHeader("karakal-app-id")).thenReturn(app.getAppId());
        when(request.getHeader(Const.FLOW_ID_HEADER)).thenReturn(FLOW_ID);
        when(request.getHeader("karakal-nonce")).thenReturn(app.getNonce());
        when(request.getBody()).thenReturn(body);
        return request;
    }

    private static byte[] challenge() {
        return new DefaultChallenge().getValue();
    }

    private User existingUser(String username, Ceremony ceremony) {
        User user = new User(username);
        user.setAppId(app.getAppId());
        user.setCredentialId(ceremony.credentialId);
        user.setPublicKeyCose(ceremony.coseKey.getPublicKey().getEncoded());
        user.setSignCount(0);
        user.setUvInitialized(true);
        user.setBackupEligible(false);
        user.setBackedUp(false);
        user.setAttestedCredentialDataCbor(Base64.getEncoder().encodeToString(
                CREDENTIAL_CONVERTER.convert(ceremony.attestedCredentialData)));
        return user;
    }

    private static String registrationResponse(Ceremony ceremony, byte[] challenge) {
        byte flags = (byte) (AuthenticatorData.BIT_UP | AuthenticatorData.BIT_UV | AuthenticatorData.BIT_AT);
        AuthenticatorData<RegistrationExtensionAuthenticatorOutput> authenticatorData =
                new AuthenticatorData<>(rpIdHash(), flags, 0, ceremony.attestedCredentialData);
        byte[] attestationObject = ATTESTATION_CONVERTER.convertToBytes(
                new AttestationObject(authenticatorData, new NoneAttestationStatement()));
        byte[] clientData = clientData("webauthn.create", challenge);

        String id = Base64UrlUtil.encodeToString(ceremony.credentialId);
        return credentialJson(id, clientData, "attestationObject", attestationObject);
    }

    private static String authenticationResponse(Ceremony ceremony, byte[] challenge) throws Exception {
        byte flags = (byte) (AuthenticatorData.BIT_UP | AuthenticatorData.BIT_UV);
        byte[] authenticatorData = AUTHENTICATOR_DATA_CONVERTER.convert(
                new AuthenticatorData<>(rpIdHash(), flags, 0, (AttestedCredentialData) null));
        byte[] clientData = clientData("webauthn.get", challenge);
        byte[] signature = sign(ceremony.keyPair, authenticatorData, clientData);

        String id = Base64UrlUtil.encodeToString(ceremony.credentialId);
        return "{"
                + "\"id\":\"" + id + "\","
                + "\"rawId\":\"" + id + "\","
                + "\"type\":\"public-key\","
                + "\"response\":{"
                + "\"clientDataJSON\":\"" + Base64UrlUtil.encodeToString(clientData) + "\","
                + "\"authenticatorData\":\"" + Base64UrlUtil.encodeToString(authenticatorData) + "\","
                + "\"signature\":\"" + Base64UrlUtil.encodeToString(signature) + "\""
                + "},"
                + "\"clientExtensionResults\":{}"
                + "}";
    }

    private static String credentialJson(String id, byte[] clientData, String secondField, byte[] secondValue) {
        return "{"
                + "\"id\":\"" + id + "\","
                + "\"rawId\":\"" + id + "\","
                + "\"type\":\"public-key\","
                + "\"response\":{"
                + "\"clientDataJSON\":\"" + Base64UrlUtil.encodeToString(clientData) + "\","
                + "\"" + secondField + "\":\"" + Base64UrlUtil.encodeToString(secondValue) + "\""
                + "},"
                + "\"clientExtensionResults\":{}"
                + "}";
    }

    private static byte[] clientData(String type, byte[] challenge) {
        String json = "{\"type\":\"" + type + "\","
                + "\"challenge\":\"" + Base64UrlUtil.encodeToString(challenge) + "\","
                + "\"origin\":\"" + ORIGIN + "\","
                + "\"crossOrigin\":false}";
        return json.getBytes(StandardCharsets.UTF_8);
    }

    private static byte[] sign(KeyPair keyPair, byte[] authenticatorData, byte[] clientData) throws Exception {
        byte[] hash = MessageDigest.getInstance("SHA-256").digest(clientData);
        byte[] signed = ByteBuffer.allocate(authenticatorData.length + hash.length)
                .put(authenticatorData)
                .put(hash)
                .array();
        Signature signature = Signature.getInstance("SHA256withECDSA");
        signature.initSign(keyPair.getPrivate());
        signature.update(signed);
        return signature.sign();
    }

    private static byte[] rpIdHash() {
        try {
            return MessageDigest.getInstance("SHA-256").digest(RP_ID.getBytes(StandardCharsets.UTF_8));
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    private static final class Ceremony {
        private final KeyPair keyPair;
        private final byte[] credentialId;
        private final EC2COSEKey coseKey;
        private final AttestedCredentialData attestedCredentialData;

        private Ceremony() throws Exception {
            KeyPairGenerator generator = KeyPairGenerator.getInstance("EC");
            generator.initialize(new ECGenParameterSpec("secp256r1"));
            keyPair = generator.generateKeyPair();
            credentialId = keyPair.getPublic().getEncoded();
            coseKey = EC2COSEKey.create((ECPublicKey) keyPair.getPublic(), COSEAlgorithmIdentifier.ES256);
            attestedCredentialData = new AttestedCredentialData(AAGUID.ZERO, credentialId, coseKey);
        }
    }
}
