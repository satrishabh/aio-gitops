package com.aio.platform.config;

import com.aio.platform.security.AioAccessPolicy;
import com.aio.platform.security.ApiTokenAuthenticationTestSupport;
import com.aio.platform.security.Entitlements;
import com.aio.platform.security.UserScope;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import org.springframework.security.config.annotation.web.configuration.EnableWebSecurity;
import org.springframework.security.oauth2.jwt.BadJwtException;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.junit.jupiter.web.SpringJUnitWebConfig;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.context.WebApplicationContext;
import org.springframework.web.servlet.config.annotation.EnableWebMvc;
import static org.mockito.Mockito.*;
import static org.springframework.security.test.web.servlet.setup.SecurityMockMvcConfigurers.springSecurity;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

/** The whole token chain: decoder → converter → shared role rules → read-only → CORS → suspension. */
@SpringJUnitWebConfig(ApiTokenSecurityConfigTest.Ctx.class)
@TestPropertySource(properties = {
        "app.api-tokens.enabled=true",
        "spring.security.oauth2.client.provider.profile.issuer-uri=" + ApiTokenAuthenticationTestSupport.ISSUER,
        "app.api-tokens.allowed-origins=https://satrishabh.github.io",
        "app.api-tokens.clients=sarvaikam-assistant,aio-helper",
        "app.api-tokens.write-clients=aio-helper",
        "app.api-tokens.open-signup-clients=sarvaikam-assistant"})
class ApiTokenSecurityConfigTest {
    static final Entitlements entitlements = mock(Entitlements.class);

    @RestController
    static class Api {
        @GetMapping("/api/me") Map<String, Object> me() { return Map.of("subject", UserScope.subject()); }
        @GetMapping("/api/projects") List<String> projects() { return List.of("shop"); }
        @GetMapping("/api/clusters") List<String> clusters() { return List.of("prod"); }
        @PostMapping("/api/projects/1/deploy") String deploy() { return "started"; }
        @PostMapping("/api/ai/messages") String ai() { return "claude"; }
        @PutMapping("/api/workspace/{name}") String save(@PathVariable String name) { return "saved " + name; }
        @PutMapping("/api/mail/preferences") String consent() { return "consent saved"; }
        @PostMapping("/api/mail/other") String other() { return "nope"; }
        @PostMapping("/api/templates/create") String create() { return "created"; }
        @PostMapping("/api/projects/{id}/runs") String runs(@PathVariable String id) { return "run " + id; }
        @PostMapping("/api/projects/{id}/promote") String promote(@PathVariable String id) { return "promoted"; }
        @DeleteMapping("/api/projects/{id}") String delete(@PathVariable String id) { return "deleted"; }
    }

    @Configuration @EnableWebMvc @EnableWebSecurity @Import({ApiTokenSecurityConfig.class, Api.class})
    static class Ctx {
        @Bean AioAccessPolicy policy() { return ApiTokenAuthenticationTestSupport.policy(List.of(), List.of("aio-business", "aio-community")); }
        @Bean Entitlements entitlements() { return entitlements; }
        /** Stands in for Keycloak's signature check: the token text names a prepared token. */
        @Bean JwtDecoder decoder() {
            return t -> switch (t) {
                case "alice" -> ApiTokenAuthenticationTestSupport.token("sarvaikam-assistant", "alice", "aio-business");
                case "carol" -> ApiTokenAuthenticationTestSupport.token("sarvaikam-assistant", "carol", "aio-community");
                case "helper-alice" -> ApiTokenAuthenticationTestSupport.token("aio-helper", "alice", "aio-business");
                case "helper-carol" -> ApiTokenAuthenticationTestSupport.token("aio-helper", "carol", "aio-community");
                case "newbie" -> ApiTokenAuthenticationTestSupport.newcomer("sarvaikam-assistant", "newbie", true);
                case "other-app" -> ApiTokenAuthenticationTestSupport.token("some-other-app", "alice", "aio-business");
                default -> throw new BadJwtException("bad signature");
            };
        }
    }

    @Autowired WebApplicationContext ctx;
    MockMvc mvc;

    @BeforeEach void setUp() {
        mvc = MockMvcBuilders.webAppContextSetup(ctx).apply(springSecurity()).build();
        reset(entitlements);
    }

    @Test void validTokenActsAsThatUserWithTheirTier() throws Exception {
        mvc.perform(get("/api/me").header("Authorization", "Bearer alice"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.subject").value(ApiTokenAuthenticationTestSupport.ISSUER + "|alice"));
        mvc.perform(get("/api/projects").header("Authorization", "Bearer alice")).andExpect(status().isOk());
        mvc.perform(get("/api/clusters").header("Authorization", "Bearer alice")).andExpect(status().isForbidden()); // admin only
        mvc.perform(get("/api/projects").header("Authorization", "Bearer carol")).andExpect(status().isOk());       // community may list
    }

    @Test void badOrForeignTokensAre401() throws Exception {
        mvc.perform(get("/api/me").header("Authorization", "Bearer forged")).andExpect(status().isUnauthorized());
        mvc.perform(get("/api/me").header("Authorization", "Bearer other-app")).andExpect(status().isUnauthorized());
    }

    @Test void readOnlyByDefault() throws Exception {
        mvc.perform(post("/api/projects/1/deploy").header("Authorization", "Bearer alice")).andExpect(status().isForbidden());
    }

    @Test void aiGatewayIsAllowedInReadOnlyModeForEveryTierButNothingElseIs() throws Exception {
        mvc.perform(post("/api/ai/messages").header("Authorization", "Bearer carol").contentType("application/json").content("{}"))
                .andExpect(status().isOk()).andExpect(content().string("claude"));            // community tester
        mvc.perform(post("/api/projects/1/deploy").header("Authorization", "Bearer alice")).andExpect(status().isForbidden());
        mvc.perform(options("/api/ai/messages").header("Origin", "https://satrishabh.github.io")
                        .header("Access-Control-Request-Method", "POST").header("Access-Control-Request-Headers", "authorization,content-type"))
                .andExpect(status().isOk()).andExpect(header().string("Access-Control-Allow-Origin", "https://satrishabh.github.io"));
    }

    @Test void ownWorkspaceIsWritableInReadOnlyModeWithVersionHeadersAllowed() throws Exception {
        mvc.perform(put("/api/workspace/chats").header("Authorization", "Bearer carol").contentType("application/json").content("{}"))
                .andExpect(status().isOk()).andExpect(content().string("saved chats"));
        mvc.perform(options("/api/workspace/chats").header("Origin", "https://satrishabh.github.io")
                        .header("Access-Control-Request-Method", "PUT").header("Access-Control-Request-Headers", "authorization,content-type,if-match"))
                .andExpect(status().isOk()).andExpect(header().string("Access-Control-Allow-Origin", "https://satrishabh.github.io"));
    }

    @Test void ownMailConsentIsWritableInReadOnlyModeButNothingElseUnderMail() throws Exception {
        mvc.perform(put("/api/mail/preferences").header("Authorization", "Bearer carol").contentType("application/json").content("{}"))
                .andExpect(status().isOk());
        mvc.perform(post("/api/mail/other").header("Authorization", "Bearer alice")).andExpect(status().isForbidden());
    }

    @Test void writeClientsMayStartSandboxesButNothingElse() throws Exception {
        mvc.perform(post("/api/templates/create").header("Authorization", "Bearer helper-alice")).andExpect(status().isOk());
        mvc.perform(post("/api/projects/7/runs").header("Authorization", "Bearer helper-alice")).andExpect(content().string("run 7"));
        mvc.perform(post("/api/projects/7/promote").header("Authorization", "Bearer helper-alice")).andExpect(status().isForbidden());
        mvc.perform(delete("/api/projects/7").header("Authorization", "Bearer helper-alice")).andExpect(status().isForbidden());
        mvc.perform(post("/api/projects/1/deploy").header("Authorization", "Bearer helper-alice")).andExpect(status().isForbidden());
        mvc.perform(post("/api/projects/x%2F..%2Fdeploy/runs").header("Authorization", "Bearer helper-alice")).andExpect(status().is4xxClientError());
    }

    @Test void otherClientsStayReadOnlyAndRolesStillApply() throws Exception {
        mvc.perform(post("/api/templates/create").header("Authorization", "Bearer alice")).andExpect(status().isForbidden());
        mvc.perform(post("/api/projects/7/runs").header("Authorization", "Bearer alice")).andExpect(status().isForbidden());
        // the helper can't give a user more than their own role allows
        mvc.perform(post("/api/templates/create").header("Authorization", "Bearer helper-carol")).andExpect(status().isForbidden());
    }

    @Test void verifiedSignUpsGetSarvaikamFeaturesButNotThePortal() throws Exception {
        mvc.perform(post("/api/ai/messages").header("Authorization", "Bearer newbie").contentType("application/json").content("{}"))
                .andExpect(status().isOk());
        mvc.perform(put("/api/workspace/chats").header("Authorization", "Bearer newbie").contentType("application/json").content("{}"))
                .andExpect(status().isOk());
        mvc.perform(put("/api/mail/preferences").header("Authorization", "Bearer newbie").contentType("application/json").content("{}"))
                .andExpect(status().isOk());
        mvc.perform(get("/api/projects").header("Authorization", "Bearer newbie")).andExpect(status().isForbidden());
        mvc.perform(get("/api/me").header("Authorization", "Bearer newbie")).andExpect(status().isForbidden());
        mvc.perform(post("/api/templates/create").header("Authorization", "Bearer newbie")).andExpect(status().isForbidden());
    }

    @Test void suspendedUsersAreCutOff() throws Exception {
        when(entitlements.suspended(ApiTokenAuthenticationTestSupport.ISSUER + "|alice")).thenReturn(true);
        mvc.perform(get("/api/projects").header("Authorization", "Bearer alice")).andExpect(status().isUnauthorized());
    }

    @Test void corsOnlyForConfiguredOriginsAndWithoutCookies() throws Exception {
        mvc.perform(options("/api/projects").header("Origin", "https://satrishabh.github.io")
                        .header("Access-Control-Request-Method", "GET").header("Access-Control-Request-Headers", "authorization"))
                .andExpect(status().isOk())
                .andExpect(header().string("Access-Control-Allow-Origin", "https://satrishabh.github.io"))
                .andExpect(header().doesNotExist("Access-Control-Allow-Credentials"));
        mvc.perform(options("/api/projects").header("Origin", "https://evil.example")
                        .header("Access-Control-Request-Method", "GET")).andExpect(status().isForbidden());
        mvc.perform(options("/api/projects/1/deploy").header("Origin", "https://satrishabh.github.io")
                        .header("Access-Control-Request-Method", "POST")).andExpect(status().isForbidden()); // read-only
    }

    @Test void requestsWithoutATokenAreLeftToThePortalChain() {
        var m = ApiTokenSecurityConfig.apiTokenRequests();
        var portal = new org.springframework.mock.web.MockHttpServletRequest("GET", "/api/projects");
        var token = new org.springframework.mock.web.MockHttpServletRequest("GET", "/api/projects");
        token.addHeader("Authorization", "Bearer x");
        var webhook = new org.springframework.mock.web.MockHttpServletRequest("POST", "/api/webhooks/github");
        webhook.addHeader("Authorization", "Bearer x");
        var spa = new org.springframework.mock.web.MockHttpServletRequest("GET", "/projects");
        spa.addHeader("Authorization", "Bearer x");
        org.assertj.core.api.Assertions.assertThat(List.of(m.matches(portal), m.matches(token), m.matches(webhook), m.matches(spa)))
                .containsExactly(false, true, false, false);
    }

    @Test void audienceMustBeAio() {
        var v = ApiTokenSecurityConfig.validator(ApiTokenAuthenticationTestSupport.ISSUER);
        org.assertj.core.api.Assertions.assertThat(v.validate(ApiTokenAuthenticationTestSupport.token("sarvaikam-assistant", "alice")).hasErrors()).isFalse();
        var wrongAud = org.springframework.security.oauth2.jwt.Jwt.withTokenValue("t").header("alg", "RS256")
                .issuer(ApiTokenAuthenticationTestSupport.ISSUER).subject("alice").audience(List.of("account"))
                .issuedAt(java.time.Instant.now()).expiresAt(java.time.Instant.now().plusSeconds(60)).build();
        org.assertj.core.api.Assertions.assertThat(v.validate(wrongAud).hasErrors()).isTrue();
        var wrongIssuer = org.springframework.security.oauth2.jwt.Jwt.withTokenValue("t").header("alg", "RS256")
                .issuer("https://profile.sarvaikam.com/realms/other").subject("alice").audience(List.of("aio-platform"))
                .issuedAt(java.time.Instant.now()).expiresAt(java.time.Instant.now().plusSeconds(60)).build();
        org.assertj.core.api.Assertions.assertThat(v.validate(wrongIssuer).hasErrors()).isTrue();
    }
}
