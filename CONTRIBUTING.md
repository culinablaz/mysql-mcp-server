# Contributing

Bug reports, statements the server refuses although they are safe, and pull requests are all welcome.

## Reporting

- **A bug or a wrongly refused statement:** open an issue with the version (`mysql-mcp-server --version`),
  the database server and version, the statement, and the message you got. Leave out hosts, users and
  passwords.
- **A way around a safety check:** do not open an issue; see [SECURITY.md](SECURITY.md).

## Building

You need Java 25 or newer. The Maven wrapper downloads the right Maven:

```bash
./mvnw -q package -DskipITs        # builds target/mysql-mcp-server.jar and runs the unit tests
./mvnw -q verify                   # also the integration tests; they need Docker and skip themselves without it
./mvnw -q -Pbundle package -DskipTests   # also target/bundle/: the bundles users download, for every system
```

A bundle is the jar, a launcher (`src/bundle/bin`) and a Java runtime that `jlink` cuts down to the
modules listed in `pom.xml` (`bundle.modules`). One machine builds them for every system, by downloading
each system's Java modules from Temurin, so the bundle profile needs a Temurin JDK on Linux or macOS. If
the server starts to use another JDK module, add it to the list; the *Bundles* workflow runs the
end-to-end tests on the Linux bundle's runtime and fails when one is missing.

While working, run only the tests for what you changed:

```bash
./mvnw -q test -Dtest='UiApiTest,ConfigGuardTest'
./mvnw -q verify -Dtest=none -Dit.test=StdioEndToEndIT
```

CI runs everything on MySQL 8.0 and 8.4 and MariaDB 10.11 and 11.4 for every pull request.

## Rules a change must keep

[CLAUDE.md](CLAUDE.md) has the code layout and the rules every change must keep. It is written for coding
agents and applies to people just the same. The ones most often relevant:

- A new statement type or SQL rule comes with accepted and rejected cases in `StatementPolicyCorpusTest`.
- When the lexer and the parser disagree, or either cannot read a statement, the statement is refused.
- Host, port, user, password and JDBC URL never appear in tool results or error messages.
- A new setting starts in `ConfigKeys`. If it can give the agent more, it goes into `ConfigGuard.widenings`, with
  cases in `ConfigGuardTest`; the same rule flags the agent's proposals in the setup page.
- When a change alters behaviour a user can see, update the page under `docs/` that describes it, and add
  a line to [CHANGELOG.md](CHANGELOG.md) under *Unreleased*.

## Pull requests

Keep a pull request to one change, say what it changes for a user and how you tested it, and make sure
`./mvnw -q verify` passes. `main` only takes pull requests with a green *Build and test* check.

## Releasing

A maintainer pushes a tag `vMAJOR.MINOR.PATCH` from `main`; the release workflow tests, publishes the jar,
the bundles and the Debian packages, moves the Homebrew formula and replaces the apt repository on GitHub
Pages with one that offers the new version.

The apt repository is signed with a key that lives only in the `APT_SIGNING_KEY` secret. It is made once;
users install its public half, so a new key means every user adds it again by hand. To make it:

```bash
export GNUPGHOME="$(mktemp -d)"
gpg --batch --passphrase '' --quick-gen-key 'mysql-mcp-server apt repository' ed25519 sign never
gpg --armor --export-secret-keys > apt-signing-key.asc
gh secret set APT_SIGNING_KEY --repo culinablaz/mysql-mcp-server < apt-signing-key.asc
```

Keep `apt-signing-key.asc` somewhere safe and offline (a password manager), then delete it and
`$GNUPGHOME`. GitHub Pages must deploy from GitHub Actions (Settings, Pages, Source), and the
`github-pages` environment must let `v*` tags deploy (Settings, Environments, github-pages, Deployment
branches and tags). Without the secret, a release skips the apt repository.
