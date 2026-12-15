package dev.mahindra.swiftcart.auth;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.catchThrowableOfType;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.UUID;

import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.jwt.JwtException;

import dev.mahindra.swiftcart.api.ApiException;
import dev.mahindra.swiftcart.config.SwiftcartProperties;
import dev.mahindra.swiftcart.queue.EntryTokenService;

/**
 * Access tokens and entry tokens are both HS256 JWTs, so the dangerous bug is one passing for the other. They use
 * different keys and a {@code typ} claim; these tests pin that down, plus expiry, tampering and ownership.
 */
class TokenSecurityTest {

    private static final String JWT_SECRET = "unit-jwt-secret-0123456789abcdef0123456789";
    private static final String ENTRY_SECRET = "unit-entry-secret-0123456789abcdef01234567";

    private final Clock now = Clock.systemUTC();
    private final SwiftcartProperties props = props(JWT_SECRET, ENTRY_SECRET);
    private final TokenService access = new TokenService(props, now);
    private final EntryTokenService entry = new EntryTokenService(props, now);

    private final Customer shopper = new Customer(UUID.randomUUID(), "asha@test.local", "$2a$04$unused", "Asha", "CUSTOMER");
    private final UUID drop = UUID.randomUUID();

    @Test
    void anAccessTokenCarriesTheCustomerAndRole() {
        Jwt jwt = access.decoder().decode(access.issue(shopper).token());

        assertThat(jwt.getSubject()).isEqualTo(shopper.id().toString());
        assertThat(jwt.getClaimAsString("role")).isEqualTo("CUSTOMER");
        assertThat(jwt.getClaimAsString("typ")).isEqualTo(TokenService.TYPE_ACCESS);
    }

    @Test
    void anEntryTokenIsNeverAcceptedAsAnAccessToken() {
        String entryToken = entry.issue(shopper.id(), drop, 1).token();

        assertThatThrownBy(() -> access.decoder().decode(entryToken)).isInstanceOf(JwtException.class);
    }

    @Test
    void anAccessTokenIsNeverAcceptedAsAnEntryToken() {
        String accessToken = access.issue(shopper).token();

        ApiException e = catchThrowableOfType(ApiException.class, () -> entry.verify(accessToken, shopper.id(), drop));

        assertThat(e.status()).isEqualTo(HttpStatus.UNAUTHORIZED);
        assertThat(e.code()).isEqualTo("entry_token_invalid");
    }

    @Test
    void aValidEntryTokenPassesOnlyForItsOwnShopperAndDrop() {
        String token = entry.issue(shopper.id(), drop, 7).token();

        assertThatCode(() -> entry.verify(token, shopper.id(), drop)).doesNotThrowAnyException();
        assertThat(catchThrowableOfType(ApiException.class, () -> entry.verify(token, UUID.randomUUID(), drop)))
                .satisfies(e -> {
                    assertThat(e.status()).isEqualTo(HttpStatus.FORBIDDEN);
                    assertThat(e.code()).isEqualTo("entry_token_mismatch");
                });
        assertThat(catchThrowableOfType(ApiException.class, () -> entry.verify(token, shopper.id(), UUID.randomUUID())).code())
                .isEqualTo("entry_token_mismatch");
    }

    @Test
    void anExpiredEntryTokenSaysSoSoTheShopperCanRejoin() {
        // issued an hour ago with the configured 10-minute TTL
        EntryTokenService earlier = new EntryTokenService(props, Clock.fixed(Instant.now().minus(Duration.ofHours(1)), ZoneOffset.UTC));
        String stale = earlier.issue(shopper.id(), drop, 1).token();

        ApiException e = catchThrowableOfType(ApiException.class, () -> entry.verify(stale, shopper.id(), drop));

        assertThat(e.status()).isEqualTo(HttpStatus.UNAUTHORIZED);
        assertThat(e.code()).isEqualTo("entry_token_expired");
    }

    @Test
    void anExpiredAccessTokenIsRejected() {
        TokenService earlier = new TokenService(props, Clock.fixed(Instant.now().minus(Duration.ofDays(2)), ZoneOffset.UTC));
        String stale = earlier.issue(shopper).token();

        assertThatThrownBy(() -> access.decoder().decode(stale)).isInstanceOf(JwtException.class);
    }

    @Test
    void aTamperedEntryTokenIsRejected() {
        String token = entry.issue(shopper.id(), drop, 1).token();
        String[] parts = token.split("\\.");
        // swap the payload for one naming another drop, keep the original signature
        String forgedPayload = java.util.Base64.getUrlEncoder().withoutPadding().encodeToString(
                new String(java.util.Base64.getUrlDecoder().decode(parts[1]), java.nio.charset.StandardCharsets.UTF_8)
                        .replace(drop.toString(), UUID.randomUUID().toString())
                        .getBytes(java.nio.charset.StandardCharsets.UTF_8));
        String forged = parts[0] + "." + forgedPayload + "." + parts[2];

        assertThat(catchThrowableOfType(ApiException.class, () -> entry.verify(forged, shopper.id(), drop)).code())
                .isEqualTo("entry_token_invalid");
    }

    @Test
    void aTokenSignedWithAnotherKeyIsRejected() {
        EntryTokenService attacker = new EntryTokenService(
                props(JWT_SECRET, "attacker-entry-secret-0123456789abcdef0123"), now);
        String forged = attacker.issue(shopper.id(), drop, 1).token();

        assertThat(catchThrowableOfType(ApiException.class, () -> entry.verify(forged, shopper.id(), drop)).code())
                .isEqualTo("entry_token_invalid");
    }

    @Test
    void aMissingEntryTokenIsUnauthorized() {
        assertThat(catchThrowableOfType(ApiException.class, () -> entry.verify(" ", shopper.id(), drop)).code())
                .isEqualTo("entry_token_missing");
    }

    @Test
    void startupRefusesWeakOrSharedSecrets() {
        assertThatThrownBy(() -> props("too-short", ENTRY_SECRET))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("at least 32 bytes");
        assertThatThrownBy(() -> props(JWT_SECRET, JWT_SECRET))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("must differ");
    }

    private static SwiftcartProperties props(String jwtSecret, String entrySecret) {
        return new SwiftcartProperties(
                new SwiftcartProperties.Security(jwtSecret, entrySecret, Duration.ofHours(12), Duration.ofMinutes(10),
                        List.of("admin@test.local"), 5, Duration.ofMinutes(15)),
                new SwiftcartProperties.Payments("simulator", null, null, new SwiftcartProperties.Simulator("sim-secret"),
                        Duration.ofMinutes(10), Duration.ofHours(1)),
                null, null, null, null, null);
    }
}
