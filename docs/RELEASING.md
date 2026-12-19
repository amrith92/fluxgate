# Stable release and Maven Central

Ratebraid publishes signed library artifacts under `io.github.amrith92` from
`amrith92/ratebraid`. The first stable release is
[v1.0.0](https://github.com/amrith92/ratebraid/releases/tag/v1.0.0).
This guide is for maintainers publishing subsequent immutable versions.

## One-time owner setup

1. Sign into [Sonatype Central Portal](https://central.sonatype.com/) using the
   GitHub account. Verify ownership of the release namespace `io.github.amrith92`;
   see [namespace verification](https://central.sonatype.org/register/namespace/).
2. Generate a [Central Portal user token](https://central.sonatype.org/publish/generate-portal-token/).
   The Portal issues a username and password/token pair; these are not your
   GitHub username/password.
3. Create or choose a release signing key, following
   [Sonatype's GPG guidance](https://central.sonatype.org/publish/requirements/gpg/).
   Publish its **public** key to a Sonatype-supported keyserver. Keep the private
   key and passphrase in secure storage. For export of an existing signing key:

   ```sh
   gpg --list-secret-keys --keyid-format LONG
   # Set KEY_FINGERPRINT to the selected signing key fingerprint first.
   umask 077
   gpg --armor --export-secret-keys "${KEY_FINGERPRINT:?Set the signing key fingerprint}" > release-private.asc
   ```

   Run on a trusted machine, restrict access to the export and remove it after
   storing the GitHub secret. Never commit it or paste it in a chat.
4. Create GitHub repository Actions environment **maven-central**, restrict it to
   `main` and configure a required reviewer (recommended). Add environment
   secrets: `CENTRAL_USERNAME`, `CENTRAL_TOKEN`, `CENTRAL_GPG_PRIVATE_KEY`
   (entire ASCII-armored signing key), `CENTRAL_GPG_PASSPHRASE`.
5. Set environment variables `RELEASE_GROUP=io.github.amrith92` and
   `RELEASE_ARTIFACT_PREFIX=ratebraid`. The workflow checks the expected
   repository and artifact prefix.

## Release

Choose a new, unpublished final semantic version following the API compatibility
contract. Merge all applicable reviewed changes, confirm the exact main CI results,
then manually select Actions → Stable release to Maven Central → Run workflow
on main and provide the version. No tag push by itself can publish. Preserve
existing tags and historical benchmark refs.

Publishing waits for Java 17/21 builds, unit and admission invariants, heavy-tail
and severe attack replays, and the current Spring Boot 4 compatibility test.
The approval-gated job checks that main has not advanced, rejects existing tags,
builds a single signed Maven-layout ZIP and verifies every public POM
coordinate, intra-project dependency and signature. It uploads only the selected
library modules (core, API, optional Resilience4j and Spring Boot starter) through
the Central Publisher Portal API with automatic publishing. It waits for
`PUBLISHED` before creating a GitHub release/tag at the exact tested commit.

Maven Central artifacts, including versions, are immutable. Do not rerun the
upload blindly if communication fails; inspect the deployment ID in the
workflow summary and the Central Portal. If Central has published but GitHub
release creation failed, recover by creating the GitHub release/tag for the
same version and exact workflow commit after verifying the Central deployment.
Never overwrite the tag or change published bytes. For a correction, release a
new version.

## Local verification

PR CI stages an example signed bundle with an ephemeral GPG key; it does not
send anything to Sonatype. Regular local publication is unsigned and does not
need credentials:

```sh
./gradlew :core:publishToMavenLocal :api:publishToMavenLocal \
  :adapters:resilience4j:publishToMavenLocal :adapters:spring-boot-starter:publishToMavenLocal
```

Signed staging is possible with the same environment variables as the release
workflow. Substitute an unpublished version for the example (1.0.1 below) and
use a fresh staging directory. Release files must never be silently overwritten.

```sh
./gradlew --no-daemon clean stageCentralArtifacts -PcentralRelease=true \
  -PreleaseVersion=1.0.1 -PreleaseGroup=io.github.amrith92 \
  -PreleaseArtifactPrefix=ratebraid
python3 scripts/central_bundle.py --staging build/central-staging \
  --destination build/central-bundle.zip --group io.github.amrith92 \
  --prefix ratebraid --version 1.0.1
```

The signing key's public half must be in the verifying GPG keyring.
The local staging script checks required POM metadata, versioned internal
dependencies, PGP signatures, sources/Javadoc/main JARs and Gradle module
metadata. It regenerates checksums and includes no credentials or unrelated
Maven metadata. The upload script requires real Portal credentials, never uses
the obsolete OSSRH endpoint, and does not retry ambiguous uploads.
