package io.github.culinablaz.safersqlmcp.config;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

class ConfigKeysTest {

    @Test
    void theLimitKeysAreTheLimitsInOrder() {
        assertThat(Limits.BUILT_IN.asMap().keySet()).containsExactlyElementsOf(ConfigKeys.LIMITS);
    }

    @Test
    void whatTheAgentMayProposeIsAConnectionSetting() {
        assertThat(ConfigKeys.PROFILE).containsAll(ConfigKeys.PROPOSABLE).containsAll(ConfigKeys.ADDRESS)
                .containsAll(ConfigKeys.LIMITS);
        assertThat(ConfigKeys.PROPOSABLE).as("the password is typed by the user, never proposed")
                .doesNotContain(ConfigKeys.PASSWORD, ConfigKeys.CONFIRM_CHANGES, ConfigKeys.ALLOW_DROP,
                        ConfigKeys.ALLOW_CALL);
    }

    /** Widening is decided by these ranks, not by the order the constants happen to be written in. */
    @Test
    void accessAndTlsAreRankedExplicitly() {
        assertThat(AccessLevel.DDL.allowsMoreThan(AccessLevel.READ_WRITE)).isTrue();
        assertThat(AccessLevel.READ_WRITE.allowsMoreThan(AccessLevel.READ_ONLY)).isTrue();
        assertThat(AccessLevel.READ_ONLY.allowsMoreThan(AccessLevel.READ_ONLY)).isFalse();
        assertThat(SslMode.DISABLED.weakerThan(SslMode.PREFERRED)).isTrue();
        assertThat(SslMode.PREFERRED.weakerThan(SslMode.REQUIRED)).isTrue();
        assertThat(SslMode.REQUIRED.weakerThan(SslMode.VERIFY_CA)).isTrue();
        assertThat(SslMode.VERIFY_CA.weakerThan(SslMode.VERIFY_IDENTITY)).isTrue();
        assertThat(SslMode.VERIFY_IDENTITY.weakerThan(SslMode.VERIFY_IDENTITY)).isFalse();
    }
}
