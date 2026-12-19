# Contributing

Use a JDK 17 or newer and Python 3.10 or newer. The Gradle wrapper pins a distribution checksum. Start with a failing test and run the complete verification. Before the first core release, follow [the local core setup](#check-a-local-core). The tests use synthetic responses and a loopback server. They require no account or API key.

```sh
./gradlew format
./gradlew check
python3 -B tests/test_gates.py
python3 tests/consumer.py --out build/dist
```

`check` runs formatting, binary API validation and the JVM tests. `consumer.py` performs a clean build, stages only in `build/repository`, verifies test reports and Maven artifacts, then compiles and runs the checkout and README in a temporary project. `--out` produces a candidate ZIP after the checks pass. Use `--offline --core .build/core` when all dependencies are cached. Never point tests at production.

## Check a local core

A Java 21 build of the shared core produces the reviewed binary while targeting Java 17. Start from the reviewed commit in a sibling [Java checkout](https://github.com/avatcado/avatcado-java). Use JDK 21 and Maven 3.9 for that build even when testing this client on JDK 17 or 25.

```sh
for project in ../avatcado-java/pom.xml ../avatcado-java/avatcado-jvm-core/pom.xml; do
  mvn -B -ntp -N -f "$project" -Dmaven.repo.local="$PWD/.build/m2" \
    -Dmaven.artifact.threads=1 -Daether.connector.http.retryHandler.count=0 clean install || exit 1
done
python3 -B tests/verify_core.py --source .build/m2 --out .build/core
./gradlew check -I tests/local-core.gradle -PlocalCore="$PWD/.build/core"
python3 -B tests/consumer.py --core .build/core --out build/dist
```

The verifier checks the binary, its POM and the parent POM against [the public checksums](tests/core.sha256) before adding them to a new local repository. Use a fresh output directory for each run. After an approved release, use `python3 -B tests/verify_core.py --avatcado --out .build/core` to stage those same three files from the [Avatcado Maven repository](https://www.avatcado.com/maven). Update the checksums only from an independently reviewed release record. Never derive them from the download being checked.

CI accepts `AVATCADO_JVM_CORE_REVISION` as a public 40-character lowercase commit ID from `avatcado/avatcado-java` before publication. Leave it unset to test the published Avatcado repository. The legacy `--central` flag is an alias for `--avatcado` in the verification script. Both paths use the same file pins. No account or credentials are required. The downloader accepts only the versioned Avatcado path, the matching immutable GitHub Release asset in `avatcado/avatcado-java` and the GitHub asset host. It checks every file against the reviewed SHA-256 pins before use.

The `Verify JVM core` job prepares the three reviewed files once per run attempt. JDK 21 runs the library and checkout checks with a fresh Gradle home. CI transfers only the versioned [Gradle dependency cache](https://docs.gradle.org/current/userguide/dependency_caching.html#sub:shared-readonly-cache) from that attempt. It excludes locks, init scripts, task outputs and local SDK artifacts. The matrix checks the artifact digest, the producer's SHA-256 and the cache layout. Each JDK then runs the full library, ABI, documentation and clean checkout checks offline. The wrapper still downloads its checksum-pinned distribution. Update the layout check when upgrading Gradle.

Run `python3 -B tests/test_inputs.py` to exercise the handoff failures. A corrupted or incomplete snapshot stops the run. Each Kotlin job downloads that attempt's artifact and checks all three files again before starting Gradle. The gateway and packaged core JAR are verified separately. If a download is missing or a checksum differs, the build stops. After a [Maven Central rate limit](https://central.sonatype.org/faq/429-error/), wait for the block to clear before starting a fresh run. Rerun all jobs together so every JDK uses a newly verified core.

When a bootstrap revision is configured, [the Maven input lock](tests/maven-inputs.sha256) covers the exact third-party JARs, POMs and deterministic ZIP used for the parent and core. A cold run downloads the files over one persistent Maven Central connection with at least 650 ms between requests. It stops on the first error or rate limit. An eight-minute request budget leaves time for the build. CI checks the archive and each file against the SHA-256 lock before invoking Maven offline. Only a protected main push can save the verified ZIP at the end of the successful producer job. Later runs require an exact cache hit and verify the entire archive and each file again. A clean miss fetches the same pinned inputs. A partial match, extra file, stale digest or malformed archive stops the run. The bootstrap never restores an SDK or a Maven settings file from this cache.

When a plugin or bootstrap dependency changes, capture the required files from a clean Maven install, review their coordinates and checksums, and use `ci_inputs.write` to compute the new ZIP hash with sorted Maven-relative paths. Exclude `com/avatcado` and Maven bookkeeping files. Run `python3 -B tests/test_maven_inputs.py` and repeat the parent and core install with `-o` and only the verified third-party files. Review any change to the lock independently. Keep the three separate SDK pins active.

## Review a change

* Keep the SDK and its public signatures independent of Java client models and builders. Add a regression test for behavior changes.
* The versioned contract contains synthetic values only. Update it from the reviewed export and keep all scenario and callback assertions active.
* Check changes in `api/avatcado-kotlin.api`. Run `./gradlew updateKotlinAbi` only after reviewing the compatibility implications. Preserve named parameters and overload behavior.
* Update `gradle.lockfile` with `./gradlew check --write-locks` when dependencies change. Verify all JVM clients against changes to the common core.
* Add executable examples and a changelog entry. Avoid credentials and customer records in commits, fixtures and issue descriptions.

## Release review

The read-only workflow assembles an unsigned candidate. The integration runner is a separate test jar and accepts only an explicit loopback gateway. A trusted release process must verify the exact candidate digest and revision against protected staging, compare the last released API and verify the release assets and checksums. A failed or missing check blocks release. Verify any detached signatures against the approved release identity. Install the released version from the Avatcado Maven repository in a fresh consumer and repeat staging verification before promoting it. Use a new version to recover from a defective release.
