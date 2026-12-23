package io.github.culinablaz.safersqlmcp.dialect;

/**
 * What a connection turned out to reach, read once when it first connects: the "device ID" that the driver's
 * {@link QuirkTable} is keyed on.
 *
 * @param product the product within the driver's family, lowercase ({@code mysql}, {@code mariadb})
 * @param version the version, as numbers
 * @param versionText the version as the server reports it ({@code 11.4.14-MariaDB-ubu2404}), for messages
 */
public record ServerIdentity(String product, ServerVersion version, String versionText) {
}
