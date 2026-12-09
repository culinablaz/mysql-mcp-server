package io.github.culinablaz.mysqlmcp.config;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Column names that usually hold secrets: passwords, tokens, API and private keys, PINs, one-time
 * codes and card security codes. Every connection masks them unless it sets {@code maskSecrets:
 * false}. The patterns are deliberately narrow where a word is common inside harmless names:
 * {@code pin} but not {@code shipping}, {@code secret} but not {@code secretary}, {@code *_token}
 * but not {@code prompt_tokens}.
 */
public final class SecretColumns {

    public static final List<String> PATTERNS = List.of(
            "*password*", "*passwd*", "pwd", "*_pwd", "pwd_*",
            "secret", "*_secret", "secret_*", "*_secret_*",
            "token", "*_token", "*token_hash*",
            "*api_key*", "*apikey*", "*auth_key*", "*private_key*", "*access_key*", "*signing_key*",
            "*encryption_key*", "*credential*",
            "salt", "*_salt",
            "pin", "*_pin", "pin_code", "pin_hash", "pincode", "*_pincode",
            "otp", "*_otp", "otp_*", "totp*",
            "cvv", "*_cvv", "cvc", "*_cvc", "*card_number*", "*cardnumber*");

    private SecretColumns() {
    }

    /** The patterns a profile masks: its own, plus the built-in ones when {@code maskSecrets} is on, without repeats. */
    public static List<String> effective(List<String> own, boolean maskSecrets) {
        Map<String, String> out = new LinkedHashMap<>();
        if (maskSecrets) {
            PATTERNS.forEach(p -> out.put(p.toLowerCase(Locale.ROOT), p));
        }
        own.forEach(p -> out.putIfAbsent(p.toLowerCase(Locale.ROOT), p));
        return new ArrayList<>(out.values());
    }
}
