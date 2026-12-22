package ch.furchert.homelab.device.config;

import ch.furchert.homelab.device.controller.DeviceController;
import ch.furchert.homelab.device.controller.ScheduleController;
import ch.furchert.homelab.device.dto.ScheduleDto;
import ch.furchert.homelab.device.service.DeviceRegistrationService;
import ch.furchert.homelab.device.service.DeviceService;
import ch.furchert.homelab.device.service.MqttClientService;
import ch.furchert.homelab.device.service.ScheduleService;
import com.nimbusds.jose.JOSEException;
import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.JWSHeader;
import com.nimbusds.jose.crypto.RSASSASigner;
import com.nimbusds.jose.jwk.JWKSet;
import com.nimbusds.jose.jwk.RSAKey;
import com.nimbusds.jose.jwk.gen.RSAKeyGenerator;
import com.nimbusds.jwt.JWTClaimsSet;
import com.nimbusds.jwt.SignedJWT;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.WebMvcTest;
import org.springframework.context.annotation.Import;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.security.core.GrantedAuthority;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

import java.io.IOException;
import java.io.OutputStream;
import java.io.UncheckedIOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Date;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Consumer;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * #81, #124: issuer and audience validation, ID-token rejection and the ADMIN rule for every
 * {@code /devices/**} and {@code /schedules/**} request, verified with the production
 * {@code JwtDecoder} against a JWKS served by the test (harness as in {@code AccessTokenTypeGateTest}).
 * Token shapes follow auth-service (homelab docs/054): {@code aud} is the client id plus the names of
 * the services the token is for, user-driven grants carry an unprefixed {@code role} claim,
 * client_credentials tokens carry none, ID tokens carry {@code azp}.
 */
@WebMvcTest({DeviceController.class, ScheduleController.class})
@Import(SecurityConfig.class)
@TestPropertySource(properties = "DEVICE_SERVICE_CLIENT_SECRET=test")
class DeviceAuthorizationTest {

    private static final String ISSUER = "https://auth.furchert.ch";
    /** This service's own name, the only accepted audience. */
    private static final String OWN_AUDIENCE = "https://device.furchert.ch";
    /** {@code aud} of a furchert-ch user access token. */
    private static final List<String> USER_TOKEN_AUDIENCES =
            List.of("furchert-ch", "https://auth.furchert.ch/api/v1", OWN_AUDIENCE);
    private static final RSAKey SIGNING_KEY = generateSigningKey();
    private static final HttpServer JWKS_SERVER = startJwksServer(SIGNING_KEY);

    private static final String CONTROL_BODY = "{\"field\":\"light\",\"state\":1}";

    @Autowired
    private MockMvc mockMvc;

    @MockitoBean
    private DeviceService deviceService;

    @MockitoBean
    private MqttClientService mqttClientService;

    @MockitoBean
    private DeviceRegistrationService deviceRegistrationService;

    @MockitoBean
    private ScheduleService scheduleService;

    @DynamicPropertySource
    static void jwkSetUri(DynamicPropertyRegistry registry) {
        registry.add("spring.security.oauth2.resourceserver.jwt.jwk-set-uri",
                () -> "http://127.0.0.1:" + JWKS_SERVER.getAddress().getPort() + "/oauth2/jwks");
    }

    @AfterAll
    static void stopJwksServer() {
        JWKS_SERVER.stop(0);
    }

    // -------------------------------------------------------------------------
    // Control: ADMIN only
    // -------------------------------------------------------------------------

    @Test
    void control_withAdminRole_reachesController() throws Exception {
        when(deviceService.getDevice(1L)).thenReturn(Optional.empty());

        mockMvc.perform(control("/devices/1/control", userToken("ADMIN")))
                .andExpect(status().isNotFound());

        verify(deviceService).getDevice(1L);
        verifyNoInteractions(mqttClientService);
    }

    @Test
    void control_withUserRole_isForbidden() throws Exception {
        mockMvc.perform(control("/devices/1/control", userToken("USER")))
                .andExpect(status().isForbidden())
                .andExpect(header().string(HttpHeaders.WWW_AUTHENTICATE, containsString("insufficient_scope")));

        verifyNoInteractions(deviceService, mqttClientService);
    }

    @Test
    void control_withClientCredentialsToken_isForbidden() throws Exception {
        // client_credentials tokens (furchert-ch server-side, device clients) carry no role claim.
        mockMvc.perform(control("/devices/1/control", clientCredentialsToken()))
                .andExpect(status().isForbidden());

        verifyNoInteractions(deviceService, mqttClientService);
    }

    @ParameterizedTest
    @ValueSource(strings = {"/devices/1/control/", "/devices/1/%63ontrol"})
    void control_pathVariantsWithUserRole_areForbidden(String path) throws Exception {
        // URI.create keeps the percent-encoding as sent; post(String) would encode it a second time.
        mockMvc.perform(post(URI.create(path))
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + userToken("USER"))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(CONTROL_BODY))
                .andExpect(status().isForbidden());

        verifyNoInteractions(deviceService, mqttClientService);
    }

    @Test
    void otherWriteMethods_withUserRole_areForbidden() throws Exception {
        String token = userToken("USER");
        for (MockHttpServletRequestBuilder request : List.of(
                put("/devices/1"), patch("/devices/1"), delete("/devices/1"), post("/devices"))) {
            mockMvc.perform(request.header(HttpHeaders.AUTHORIZATION, "Bearer " + token)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("{}"))
                    .andExpect(status().isForbidden());
        }

        verifyNoInteractions(deviceService, mqttClientService);
    }

    // -------------------------------------------------------------------------
    // Schedules (#41, #124): same rule as /devices
    // -------------------------------------------------------------------------

    @Test
    void scheduleWrites_withUserOrClientCredentialsToken_areForbidden() throws Exception {
        String schedule = "{\"deviceName\":\"terra1\",\"field\":\"light\",\"state\":1,"
                + "\"cronExpression\":\"0 0 8 * * *\",\"active\":true}";
        for (String token : List.of(userToken("USER"), clientCredentialsToken())) {
            for (MockHttpServletRequestBuilder request : List.of(
                    post("/schedules"), put("/schedules/1"), delete("/schedules/1"))) {
                mockMvc.perform(request.header(HttpHeaders.AUTHORIZATION, "Bearer " + token)
                                .contentType(MediaType.APPLICATION_JSON)
                                .content(schedule))
                        .andExpect(status().isForbidden());
            }
        }

        verifyNoInteractions(scheduleService);
    }

    @Test
    void scheduleCreate_withAdminRole_reachesController() throws Exception {
        when(scheduleService.create(any())).thenReturn(new ScheduleDto(
                1L, "terra1", "light", 1, "{\"LightState\":1}", "0 0 8 * * *", true, null));

        mockMvc.perform(post("/schedules")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + userToken("ADMIN"))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"deviceName\":\"terra1\",\"field\":\"light\",\"state\":1,"
                                + "\"cronExpression\":\"0 0 8 * * *\",\"active\":true}"))
                .andExpect(status().isCreated());

        verify(scheduleService).create(any());
    }

    @Test
    void scheduleReads_withUserOrClientCredentialsToken_areForbidden() throws Exception {
        for (String token : List.of(userToken("USER"), clientCredentialsToken())) {
            for (String path : List.of("/schedules", "/schedules/1")) {
                mockMvc.perform(get(path).header(HttpHeaders.AUTHORIZATION, "Bearer " + token))
                        .andExpect(status().isForbidden());
            }
        }

        verifyNoInteractions(scheduleService);
    }

    @Test
    void scheduleReads_withAdminRole_areOk() throws Exception {
        when(scheduleService.list(null)).thenReturn(List.of());

        mockMvc.perform(get("/schedules").header(HttpHeaders.AUTHORIZATION, "Bearer " + userToken("ADMIN")))
                .andExpect(status().isOk());
    }

    // -------------------------------------------------------------------------
    // Reads: ADMIN only (#124)
    // -------------------------------------------------------------------------

    @Test
    void getDevices_withUserRole_isForbidden() throws Exception {
        for (String path : List.of("/devices", "/devices/1")) {
            mockMvc.perform(get(path).header(HttpHeaders.AUTHORIZATION, "Bearer " + userToken("USER")))
                    .andExpect(status().isForbidden())
                    .andExpect(header().string(HttpHeaders.WWW_AUTHENTICATE, containsString("insufficient_scope")));
        }

        verifyNoInteractions(deviceService);
    }

    @Test
    void getDevices_withClientCredentialsToken_isForbidden() throws Exception {
        // Right audience, but no role.
        mockMvc.perform(get("/devices").header(HttpHeaders.AUTHORIZATION, "Bearer " + clientCredentialsToken()))
                .andExpect(status().isForbidden());

        verifyNoInteractions(deviceService);
    }

    @Test
    void getDevices_withAdminRole_isOk() throws Exception {
        when(deviceService.getAllDevices()).thenReturn(List.of());

        mockMvc.perform(get("/devices").header(HttpHeaders.AUTHORIZATION, "Bearer " + userToken("ADMIN")))
                .andExpect(status().isOk());

        verify(deviceService).getAllDevices();
    }

    // -------------------------------------------------------------------------
    // Audience: only tokens that name this service (#81, homelab docs/054)
    // -------------------------------------------------------------------------

    @ParameterizedTest
    @ValueSource(strings = {"furchert-ch", "litellm", "device-service", "terra1",
            "https://auth.furchert.ch/api/v1", "https://data.furchert.ch", "https://device.furchert.ch/"})
    void otherAudience_withAdminRole_isUnauthorized(String audience) throws Exception {
        // A client id (furchert-ch included) or another service's name, even with an ADMIN role.
        assertUnauthorized(token(claims -> claims.audience(audience).claim("role", "ADMIN")));
    }

    @Test
    void missingAudience_withAdminRole_isUnauthorized() throws Exception {
        assertUnauthorized(token(claims -> claims.claim("role", "ADMIN")));
    }

    @Test
    void furchertChServiceTokenForDataService_isUnauthorized() throws Exception {
        assertUnauthorized(token(claims -> claims.subject("furchert-ch")
                .audience(List.of("furchert-ch", "https://data.furchert.ch"))
                .claim("scope", List.of("netmon:read"))));
    }

    @Test
    void ownAudienceAlone_isAccepted() throws Exception {
        // No client id needed. The usual shape with several values is covered by userToken().
        when(deviceService.getAllDevices()).thenReturn(List.of());

        mockMvc.perform(get("/devices").header(HttpHeaders.AUTHORIZATION, "Bearer " + token(claims -> claims
                        .audience(OWN_AUDIENCE).claim("role", "ADMIN"))))
                .andExpect(status().isOk());
    }

    // -------------------------------------------------------------------------
    // Issuer and ID tokens: 401 before authorization
    // -------------------------------------------------------------------------

    @Test
    void wrongIssuer_isUnauthorized() throws Exception {
        assertUnauthorized(token(claims -> claims
                .issuer("https://evil.example").audience(OWN_AUDIENCE).claim("role", "ADMIN")));
    }

    @Test
    void missingIssuer_isUnauthorized() throws Exception {
        assertUnauthorized(token(claims -> claims.issuer(null).audience(OWN_AUDIENCE).claim("role", "ADMIN")));
    }

    @Test
    void idToken_isUnauthorized() throws Exception {
        // A real furchert-ch ID token has aud = the client id only. Here the audience matches, so the
        // azp check is what rejects it.
        assertUnauthorized(token(claims -> claims
                .audience(USER_TOKEN_AUDIENCES)
                .claim("azp", "furchert-ch")
                .claim("role", "ADMIN")));
    }

    // -------------------------------------------------------------------------
    // Authority mapping
    // -------------------------------------------------------------------------

    @Test
    void converter_mapsRoleAndScopes() {
        Jwt jwt = Jwt.withTokenValue("t").header("alg", "RS256")
                .claim("role", "ADMIN")
                .claim("scope", List.of("openid", "profile"))
                .build();

        List<String> authorities = SecurityConfig.jwtAuthenticationConverter().convert(jwt).getAuthorities()
                .stream().map(GrantedAuthority::getAuthority).toList();

        assertThat(authorities).contains("ROLE_ADMIN", "SCOPE_openid", "SCOPE_profile");
    }

    @Test
    void converter_withoutRole_yieldsNoRoleAuthority() {
        Jwt jwt = Jwt.withTokenValue("t").header("alg", "RS256")
                .claim("scope", List.of("netmon:read"))
                .build();

        List<String> authorities = SecurityConfig.jwtAuthenticationConverter().convert(jwt).getAuthorities()
                .stream().map(GrantedAuthority::getAuthority).toList();

        assertThat(authorities).contains("SCOPE_netmon:read").noneMatch(a -> a.startsWith("ROLE_"));
    }

    // -------------------------------------------------------------------------
    // Helpers
    // -------------------------------------------------------------------------

    private void assertUnauthorized(String token) throws Exception {
        mockMvc.perform(get("/devices").header(HttpHeaders.AUTHORIZATION, "Bearer " + token))
                .andExpect(status().isUnauthorized())
                .andExpect(header().string(HttpHeaders.WWW_AUTHENTICATE, containsString("invalid_token")));
        mockMvc.perform(control("/devices/1/control", token))
                .andExpect(status().isUnauthorized())
                .andExpect(header().string(HttpHeaders.WWW_AUTHENTICATE, containsString("invalid_token")));

        verifyNoInteractions(deviceService, mqttClientService);
    }

    private static MockHttpServletRequestBuilder control(String path, String token) {
        return post(path)
                .header(HttpHeaders.AUTHORIZATION, "Bearer " + token)
                .contentType(MediaType.APPLICATION_JSON)
                .content(CONTROL_BODY);
    }

    /** furchert-ch access token of a signed-in user (authorization_code). */
    private static String userToken(String role) throws JOSEException {
        return token(claims -> claims.audience(USER_TOKEN_AUDIENCES).claim("role", role));
    }

    /** A client_credentials access token for this service (none is issued today): no role claim. */
    private static String clientCredentialsToken() throws JOSEException {
        return token(claims -> claims
                .subject("furchert-ch")
                .audience(List.of("furchert-ch", OWN_AUDIENCE))
                .claim("scope", List.of("netmon:read")));
    }

    private static String token(Consumer<JWTClaimsSet.Builder> customizer) throws JOSEException {
        Instant now = Instant.now();
        JWTClaimsSet.Builder claims = new JWTClaimsSet.Builder()
                .issuer(ISSUER)
                .subject("owner")
                .issueTime(Date.from(now))
                .notBeforeTime(Date.from(now))
                .expirationTime(Date.from(now.plusSeconds(600)))
                .jwtID(UUID.randomUUID().toString());
        customizer.accept(claims);
        SignedJWT jwt = new SignedJWT(
                new JWSHeader.Builder(JWSAlgorithm.RS256).keyID(SIGNING_KEY.getKeyID()).build(),
                claims.build());
        jwt.sign(new RSASSASigner(SIGNING_KEY));
        return jwt.serialize();
    }

    private static RSAKey generateSigningKey() {
        try {
            return new RSAKeyGenerator(2048).keyID("authz-test-key").generate();
        } catch (JOSEException e) {
            throw new IllegalStateException(e);
        }
    }

    private static HttpServer startJwksServer(RSAKey key) {
        byte[] body = new JWKSet(key.toPublicJWK()).toString().getBytes(StandardCharsets.UTF_8);
        try {
            HttpServer server = HttpServer.create(
                    new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
            server.createContext("/oauth2/jwks", exchange -> {
                exchange.getResponseHeaders().add(HttpHeaders.CONTENT_TYPE, MediaType.APPLICATION_JSON_VALUE);
                exchange.sendResponseHeaders(200, body.length);
                try (OutputStream out = exchange.getResponseBody()) {
                    out.write(body);
                }
            });
            server.start();
            return server;
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }
}
