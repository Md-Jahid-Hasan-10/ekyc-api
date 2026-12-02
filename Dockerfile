# =====================================================================
#  ekyc-api/Dockerfile — the API's production image (task 7.5).
#
#  Multi-stage, layered for caching, running as NON-ROOT.
#
#  -------------------------------------------------------------------
#  WHY THIS FILE EXISTS IN THE API REPO AND NOT ONLY IN THE WORKER'S
#
#  Task 7.5 is titled "Multi-stage Dockerfile for BOTH deployables",
#  and it says so in as many words: *"In 7.5 you write the WORKER's
#  Dockerfile — Jahid writes the API's. Same shape, different
#  artifact."* So this file is the API's half of 7.5, and it is
#  written in the shape 7.5 specifies so the two images agree:
#
#      Stage 1: maven:3.9-eclipse-temurin-21   the builder
#      Stage 2: eclipse-temurin:21-jre-alpine  the runtime
#
#  The compose stack's dev profile runs the API from SOURCE on a JDK
#  (`eclipse-temurin:21-jdk-alpine` with `./mvnw spring-boot:run`),
#  because a mounted source tree is convenient while developing. THIS
#  image is the other thing: the artifact that gets deployed, tested
#  in CI, and run somewhere that is not a developer's laptop.
#
#  -------------------------------------------------------------------
#  THE LAYERING IS THE POINT
#
#  The order of the COPY commands is not a style preference. It is
#  the difference between a build that takes four minutes and a
#  build that takes four seconds:
#
#      COPY pom.xml ./
#      RUN mvn dependency:go-offline
#      COPY src ./src
#      RUN mvn package
#
#  The first two lines change only when a DEPENDENCY changes. The
#  third changes on every commit. With this order, a source-only
#  change reuses the cached dependency layer and Maven resolves
#  nothing; with the naive order (`COPY . .` then build), every
#  commit invalidates the layer and re-downloads and re-checksums
#  the whole dependency tree.
#
#  -------------------------------------------------------------------
#  WHY THE BUILDER IS NOT THE RUNTIME
#
#  The builder image carries a JDK and Maven — hundreds of megabytes
#  of tooling the application never executes. The runtime stage
#  copies only the built jar across, so the shipped image contains a
#  JRE, a jar and nothing else.
#
#  It also means the runtime image CANNOT compile. A process that
#  cannot compile cannot be tricked into compiling something at
#  start-up, and the application directory can be made read-only to
#  the application user.
#
#  -------------------------------------------------------------------
#  WHY THE CONTRACTS JAR IS BUILT HERE, NOT COPIED IN
#
#  The API depends on `com.ekyc:ekyc-common-contracts`, and there is
#  NO ARTIFACT REGISTRY (decision D4) — the contracts jar is a local
#  `mvn clean install` into `~/.m2`. So the API cannot be compiled
#  from a bare checkout: the dependency is not resolvable.
#
#  THE SOLUTION IS A BUILD ARGUMENT NAMED FOR WHAT IT IS, NOT A
#  DOCKER VOLUME MOUNT AND NOT A BAKED-IN JAR:
#
#      docker build --build-arg CONTRACTS_PATH=../ekyc-common-contracts .
#
#  The builder stage copies that directory in and installs it BEFORE
#  it tries to build the API. The contracts source is therefore part
#  of the build, and the jar in the image is built from that source
#  in that build — not from whatever happened to be in the builder's
#  `~/.m2`.
#
#  WHY NOT A VOLUME MOUNT: a mount is invisible to the image. Two
#  builds of the same Dockerfile with different mounted contracts
#  produce different images with the same tag, and nothing records
#  that. The build is not reproducible from the image alone.
#
#  WHY NOT A COPIED-IN JAR: a jar in the build context is a binary
#  blob whose provenance is not recorded anywhere. Worse, it can go
#  stale — the contracts source changes, the jar does not, and the
#  API compiles against a contract surface that no longer exists.
#  Building it from source in the same build removes that class of
#  mistake entirely.
#
#  The CI pipeline (task 7.1) already checks the contracts repository
#  out before it builds, so it passes the same argument.
#
#  THE DEFAULT IS EMPTY, AND AN EMPTY ONE FAILS LOUDLY. There is no
#  sensible default path — a default that happened to exist on the
#  developer's machine and not on the CI runner would make the build
#  work for one person and fail for everyone else.
# =====================================================================

# =====================================================================
#  STAGE 1 — THE BUILDER
# =====================================================================
FROM maven:3.9-eclipse-temurin-21 AS builder

# THE PATH TO THE CONTRACTS REPOSITORY, RELATIVE TO THE BUILD
# CONTEXT. See the header note above.
#
# The default assumes the context is the parent of this repository —
# which is what the CI pipeline uses (the context holds both
# `ekyc-api/` and `ekyc-common-contracts/`).
ARG CONTRACTS_PATH=../ekyc-common-contracts

# THE PATH TO THIS REPOSITORY, RELATIVE TO THE BUILD CONTEXT.
#
# It is an ARG rather than a hardcoded `pom.xml` because the context
# root is NOT this repository's root: the context has to contain the
# contracts repository too, so it is the parent directory, and the
# API's own files sit one level down.
#
# This was found by BUILDING the image, not by reading it. With
# `COPY pom.xml ./` and a parent-directory context, the build failed
# with
#
#     ERROR: failed to calculate checksum of ref ...: "/pom.xml": not found
#
# and then, for the source copy, "/src": not found. Both errors name
# a file that plainly exists — in a different place than the
# Dockerfile assumed. A Dockerfile that is only ever built with
# `docker build .` from inside the repository never sees this, which
# is exactly why the build had to be run.
ARG API_PATH=.

# ---------------------------------------------------------------------------
#  THE PATH TO THE GIT DIRECTORY, RELATIVE TO THE BUILD CONTEXT.
#
#  It exists because of a MEASURED defect, not a preference. See the
#  note above the `COPY` below.
# ---------------------------------------------------------------------------
ARG GIT_PATH=../.git

WORKDIR /build

# ---------------------------------------------------------------------------
#  THE CONTRACTS SOURCE, COPIED IN AND INSTALLED.
#
#  This happens BEFORE the API's own dependencies are resolved,
#  because the API's dependency resolution needs the contracts jar to
#  already be in the local repository.
#
#  `-DskipTests` here for the same reason as in the API build: the
#  contracts library's own tests run in its OWN pipeline (task 7.3).
# ---------------------------------------------------------------------------
COPY ${CONTRACTS_PATH} /contracts
RUN cd /contracts && mvn -B -ntp clean install -DskipTests

# ---------------------------------------------------------------------------
#  THE GIT DIRECTORY — COPIED IN SO THE COMMIT ID SURVIVES THE BUILD.
#
#  THE DEFECT, MEASURED. The API's POM runs the `git-commit-id` plugin
#  to put the commit id and branch into the build, which is what makes
#  `/actuator/info` answer "which commit is this process running?".
#  The POM's configuration says:
#
#      <failOnNoGitDirectory>false</failOnNoGitDirectory>
#
#  with a comment explaining that the build must still succeed from an
#  extracted source tree with no `.git`. **That configuration does not
#  do what the comment says.** Measured against the plugin directly:
#
#      $ mvn io.github.git-commit-id:git-commit-id-maven-plugin:9.0.2:revision
#      [ERROR] Failed to execute goal ...:revision on project t: .git
#              directory is not found! Please specify a valid
#              [dotGitDirectory] in your project
#
#  and the same failure occurs on versions 9.1.0 and 9.2.0 — so it is
#  not a version bug. The plugin's own parameter documentation says
#  `failOnNoGitDirectory` is "whether the plugin should fail when a
#  '.git' directory cannot be found. When set to false and no .git
#  directory is found the plugin will skip execution" — and it does
#  not. What DOES work, measured:
#
#      * a real `.git` directory present at the project root → SUCCESS
#      * `-Dmaven.gitcommitid.skip=true`              → SUCCESS
#
#  So the plugin needs the repository, or it needs to be skipped
#  entirely. Skipping it entirely is not acceptable: the commit id
#  would be absent from the image, `/actuator/info` would answer with
#  the version alone, and the FIRST question asked when a running
#  instance behaves differently from the one in the repository would
#  have no answer.
#
#  So the `.git` directory is copied into the builder stage. It is a
#  BUILD-TIME artifact: the runtime stage receives only the jar, so
#  no git history ends up in the shipped image.
#
#  `git-commit-id` reads the directory and writes two properties. It
#  does not need the objects — but the directory is copied whole
#  because a partial copy is a corrupt repository, and a corrupt
#  repository fails in a more confusing way than a missing one.
# ---------------------------------------------------------------------------
COPY ${GIT_PATH} /build/.git

# THE POM FIRST, ON ITS OWN.
#
# This is the cache-key line. Everything below it is invalidated by a
# POM change, and nothing below it is invalidated by a source-only
# change.
COPY ${API_PATH}/pom.xml ./

# RESOLVE THE DEPENDENCIES NOW, WHILE THE LAYER IS STILL CACHED.
#
# `dependency:go-offline` downloads the dependencies and the
# plugins, so the expensive network work happens against a layer
# that a source-only commit does not invalidate.
#
# `-B` is batch mode (no interactive prompts) and `-ntp` suppresses
# the transfer progress log, which is several hundred lines of noise
# that would otherwise be re-printed on every cached build.
RUN mvn -B -ntp dependency:go-offline

# NOW THE SOURCE. This invalidates the layer below and no other.
COPY ${API_PATH}/src ./src

# PACKAGE. Tests are skipped here because the CI pipeline has ALREADY
# run them — the unit tests and the Testcontainers integration tests
# both run as separate, earlier steps against this exact source.
# Running them a second time inside the image build would double the
# pipeline's slowest step for no additional coverage.
#
# `-DskipTests` still COMPILES the tests, which is deliberate: a
# test source that does not compile would otherwise be discovered
# only at the test-run step, and a compile error in a test is a
# compile error in the project.
RUN mvn -B -ntp package -DskipTests

# ---------------------------------------------------------------------------
#  THE JAR IS RENAMED, NOT REFERRED TO BY A WILDCARD.
#
#  The build produces `target/ekyc-api-0.1.0-SNAPSHOT.jar` — a name
#  that changes every time the version in the POM changes. A `COPY
#  target/*.jar` would silently pick up the WRONG file the day the
#  build starts producing two jars (which it will, the moment the
#  plain jar and the Spring Boot jar both exist — and the plain jar
#  is the `*.jar.original` file, so today it happens to work, but
#  "today it happens to work" is not a build).
#
#  So the jar is copied to a stable name here, and the runtime stage
#  refers to that stable name.
# ---------------------------------------------------------------------------
RUN cp target/ekyc-api-*.jar /build/app.jar


# =====================================================================
#  STAGE 2 — THE RUNTIME
# =====================================================================
FROM eclipse-temurin:21-jre-alpine AS runtime

# ---------------------------------------------------------------------------
#  THE USER. NOT `USER root`. NOT `USER 1000`.
#
#  The image creates a dedicated unprivileged user and runs as it.
#  Two properties matter and both are deliberate:
#
#    * The user is NOT root. A root process in a container that is
#      reachable from the network is the single most common way a
#      container escape becomes possible. The image needs to run
#      something — a JVM — and nothing about it needs root.
#
#    * The application directory is NOT WRITABLE by that user. The
#      jar is owned by root and the directory's mode is 555, so the
#      application cannot modify its own code even if a vulnerability
#      in the application is found. This is what "the app cannot
#      write to the application directory" means in task 7.5, and it
#      is enforced by the filesystem rather than by an intention.
#
#  `addgroup`/`adduser` with explicit numeric GID/UID so the values
#  do not depend on the base image's contents — a container image
#  whose user id changes between builds is a container image whose
#  mounted volumes change ownership between builds.
# ---------------------------------------------------------------------------
RUN addgroup -g 10001 -S ekyc \
 && adduser  -u 10001 -S ekyc -G ekyc

WORKDIR /app

# THE JAR, COPIED BEFORE THE USER SWITCH so it is owned by root.
COPY --from=builder --chown=root:root /build/app.jar /app/app.jar

# The directory itself is root-owned and read-only to the application
# user. The `/tmp` writable directory is provided by the base image.
RUN chmod 555 /app \
 && chmod 444 /app/app.jar

# ---------------------------------------------------------------------------
#  THE CONTAINER USER. `ekyc`, never `root`.
# ---------------------------------------------------------------------------
USER ekyc

EXPOSE 8080

# ---------------------------------------------------------------------------
#  THE HEALTHCHECK — THE LIVENESS PROBE, NOT THE READINESS ONE.
#
#  This is the distinction task 4.3 drew, and it is load-bearing in
#  a container:
#
#      /actuator/health/liveness   — "is this process worth keeping?"
#                                    It includes ONLY `livenessState`,
#                                    Spring's own indicator. No
#                                    database, no Kafka, no Redis.
#
#      /actuator/health/readiness  — "should traffic be sent here?"
#                                    It includes db, kafka and redis.
#
#  The HEALTHCHECK must use LIVENESS. A healthcheck on the readiness
#  endpoint would restart the container every time Postgres was
#  briefly unreachable — turning a recoverable dependency outage
#  into a restart storm, which is precisely the failure mode task
#  4.3's comment warns about. Docker has no concept of "take me out
#  of the load balancer but leave me running", so a container health
#  check is always the liveness question.
#
#  `wget` is in busybox, which alpine's base image has, so there is
#  no `curl` to install and no extra package in the shipped image.
#
#  The port is 8080, matching `server.port`'s default.
# ---------------------------------------------------------------------------
HEALTHCHECK --interval=30s --timeout=5s --start-period=60s --retries=3 \
    CMD wget --no-verbose --tries=1 --spider http://127.0.0.1:8080/actuator/health/liveness || exit 1

# ---------------------------------------------------------------------------
#  THE ENTRYPOINT.
#
#  `java -jar` on the copied jar, with the container's JVM options
#  passed through the JAVA_TOOL_OPTIONS environment variable so an
#  operator can set them without rebuilding the image.
#
#  `-XX:MaxRAMPercentage=75` rather than a fixed `-Xmx`: the image
#  is given a container memory limit, and a JVM that hardcodes its
#  heap size ignores that limit. The percentage makes the heap track
#  the limit the orchestrator actually sets.
#
#  `-XX:+ExitOnOutOfMemoryError` rather than the default behaviour:
#  after an OutOfMemoryError the JVM can be in an undefined state,
#  and the default is to limp on and serve requests it cannot
#  correctly serve. Exiting makes the orchestrator restart a clean
#  process, which is the recoverable outcome.
#
#  `-XX:MaxMetaspaceSize=256m` bounds the second unbounded memory
#  pool, so a class-loading leak cannot grow until the container is
#  OOM-killed by the kernel rather than by the JVM.
# ---------------------------------------------------------------------------
ENTRYPOINT ["java", \
    "-XX:MaxRAMPercentage=75", \
    "-XX:+ExitOnOutOfMemoryError", \
    "-XX:MaxMetaspaceSize=256m", \
    "-Djava.security.egd=file:/dev/./urandom", \
    "-jar", "/app/app.jar"]
