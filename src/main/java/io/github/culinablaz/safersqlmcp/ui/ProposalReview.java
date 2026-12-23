package io.github.culinablaz.safersqlmcp.ui;

import static io.github.culinablaz.safersqlmcp.config.ConfigKeys.*;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.stream.Collectors;

import io.github.culinablaz.safersqlmcp.config.ConfigGuard;
import io.github.culinablaz.safersqlmcp.config.ConnectionProfile;
import io.github.culinablaz.safersqlmcp.config.TunnelCommand;

/**
 * What the agent's proposal would change, as the setup page shows it for review. Whether a change
 * gives the agent more is {@link ConfigGuard#widenings}' answer, the same rule that holds back edits
 * made to the file outside the page, so the two cannot drift apart.
 */
final class ProposalReview {

    /**
     * @param changes one row per setting that changes: {@code field}, {@code from}, {@code to} and a
     *     {@code flag} ({@code command}, {@code address}, {@code escalation} or {@code null})
     * @param addressChanged whether a saved password would go somewhere else, so it must be typed again
     * @param escalates whether the user must tick a box before saving
     */
    record Result(List<Map<String, Object>> changes, boolean addressChanged, boolean escalates) {
    }

    private ProposalReview() {
    }

    /**
     * The connection in the form's shape once {@code fields} are applied to {@code before}, with what
     * the form would drop along with them.
     *
     * @param savedTunnel the saved connection's tunnel command, or {@code null}
     */
    static Map<String, Object> apply(Map<String, Object> before, Map<String, Object> fields, String savedTunnel,
            boolean edit) throws ApiException {
        Map<String, Object> after = new LinkedHashMap<>(before);
        for (String key : PROPOSABLE) {
            if (fields.containsKey(key)) {
                after.put(key, fields.get(key));
            }
        }
        // A tunnel replaces host and port; a host without a tunnel means connecting directly again.
        String tunnel = ProfileForm.str(fields.get(TUNNEL));
        if (tunnel != null && !tunnel.isBlank()) {
            tunnel = tunnel.strip();
            after.put(TUNNEL, tunnel);
            after.remove(HOST);
            after.remove(PORT);
            if (!tunnel.equals(savedTunnel)) {
                try {
                    TunnelCommand.parse(tunnel).checkSuggested();
                } catch (IllegalArgumentException e) {
                    throw new ApiException(400, e.getMessage());
                }
            }
        } else if (fields.containsKey(TUNNEL) || fields.containsKey(HOST)) {
            after.remove(TUNNEL);
        }
        // Flags that the proposed access level does not allow go, as they do in the form.
        String access = Objects.toString(after.get(ACCESS), "read-only");
        if (!"ddl".equals(access)) {
            after.remove(ALLOW_DROP);
        }
        if ("read-only".equals(access)) {
            after.remove(ALLOW_CALL);
        } else {
            after.remove(REQUIRE_READ_ONLY_GRANTS);
        }
        if (!edit) {
            after.put(PASSWORD, ProfileForm.describeSecret(null));
        }
        return after;
    }

    /**
     * Compares the proposal with the saved connection.
     *
     * @param current the saved connection, or {@code null} for a new one
     * @param given the keys the agent sent: for a new connection, only those are listed
     */
    static Result compare(ConnectionProfile current, ConnectionProfile proposed, Set<String> given) {
        boolean edit = current != null;
        List<ConfigGuard.Widening> widenings = edit ? ConfigGuard.widenings(current, proposed)
                : ConfigGuard.wideningsOfNew(proposed);
        Set<String> widened = widenings.stream().map(ConfigGuard.Widening::key).collect(Collectors.toSet());

        List<Map<String, Object>> changes = new ArrayList<>();
        boolean addressChanged = false;
        boolean escalates = false;
        for (String key : PROPOSABLE) {
            Object from = edit ? value(current, key) : null;
            Object to = value(proposed, key);
            if (edit ? Objects.equals(from, to) : !given.contains(key)) {
                continue;
            }
            String flag = null;
            if (key.equals(TUNNEL) && to != null) {
                // It runs on the user's computer: always shown, always needs the tick.
                flag = "command";
                escalates = true;
                addressChanged |= edit;
            } else if (edit && ADDRESS.contains(key)) {
                flag = "address";
                addressChanged = true;
            } else if (widened.contains(key)) {
                flag = "escalation";
                escalates = true;
            }
            Map<String, Object> change = new LinkedHashMap<>();
            change.put("field", key);
            change.put("from", from);
            change.put("to", to);
            change.put("flag", flag);
            changes.add(change);
        }
        // More that comes along without a row of its own (changes no longer waiting for approval when
        // access rises) still needs the tick. Address changes are handled above: the password is typed again.
        escalates |= widenings.stream().anyMatch(w -> !ADDRESS.contains(w.key()) && !PROPOSABLE.contains(w.key()));
        return new Result(changes, addressChanged, escalates);
    }

    /** A setting as the review shows it. */
    private static Object value(ConnectionProfile p, String key) {
        return switch (key) {
            case DESCRIPTION -> p.description();
            case TYPE -> p.type();
            case HOST -> p.hasTunnel() ? null : p.host();
            case PORT -> p.hasTunnel() ? null : p.port();
            case TUNNEL -> p.tunnel();
            case USER -> p.user();
            case DATABASE -> p.database();
            case ACCESS -> p.access().configName();
            case SCHEMAS -> p.schemas();
            case DENY_TABLE_DATA -> p.denyTableData();
            case MASK_COLUMNS -> p.maskColumns();
            case SSL_MODE -> p.sslMode().name();
            case ALLOW_PUBLIC_KEY_RETRIEVAL -> p.allowPublicKeyRetrieval();
            case PRIVACY_REVIEWED -> p.privacyReviewed();
            default -> throw new IllegalArgumentException(key);
        };
    }
}
