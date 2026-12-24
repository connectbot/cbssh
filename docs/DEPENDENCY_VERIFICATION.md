# Reviewing Gradle dependency updates

Renovate updates the version catalog. CI checks the new artifacts against
the existing signing keys and checksums. A passing strict build normally
needs no metadata change. For repository errors such as HTTP 429, retry
the build when the repository is available.

When Gradle produces a dependency verification report, the failed build
uploads it as `dependency-verification-<jdk>-<attempt>` along with any
candidate files Gradle could generate. Start with the HTML report to
identify the exact components and failure reasons.

To reproduce the preview on the update branch, run from the project root.

```sh
./gradlew --write-verification-metadata pgp,sha256 --export-keys --dry-run dependencies
git diff --no-index gradle/verification-metadata{,.dryrun}.xml
git diff --no-index gradle/verification-keyring{,.dryrun}.keys
```

The Bash diff commands return 1 when files differ. The preview can include
unrelated configurations and previously ignored keys. Review each addition
before copying it to the tracked files.

- For a new signer, confirm the full fingerprint through the publisher's
  independent release documentation. Include the corresponding public key
  block and scope trust to the relevant group and module.
- For an unsigned artifact, independently confirm its SHA-256 and pin the
  exact file and version. Investigate changed hashes or invalid signatures
  before proceeding.
- Preserve existing trust scopes, ignored keys and historical checksums
  unless the change has been separately reviewed.

Run `./gradlew --dependency-verification strict build koverXmlReport` and
review the final diff before committing. The preview never updates CI trust.
