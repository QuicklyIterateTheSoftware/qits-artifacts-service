# qits-artifacts as a GraalVM-native container IMAGE — the same shape as qits-gateway's and
# qits-workspace-daemon's docker/Dockerfile: a Mandrel builder stage compiles the binary, a minimal
# runtime stage carries only it.
#
# This file is not how the binary is built; it is how the binary is SHIPPED. `.sdkmanrc` names a
# GraalVM (25.0.2-graalce), so `sdk env && ./mvnw verify -Dnative` produces
# service/target/qits-artifacts locally in about a minute with no container involved. What this adds
# is the image around it — and a way for a machine with no GraalVM (a CI runner, a laptop on a plain
# OpenJDK) to get a binary at all, since the builder stage brings its own native-image.
#
# Build from the repo root:
#
#     docker build -t qits/artifacts:latest -f docker/Dockerfile .
#
# --- this image is STATELESS, and does NOT run with an empty environment ---------------------------
# There is no volume, no /data and no blob directory. Everything this service stores — metadata rows
# AND blob bytes — is in one PostgreSQL database, so the container's filesystem holds nothing worth
# keeping and a restart loses only in-flight upload sessions. The OCI distribution spec permits
# exactly that: a blob-upload session is resumable state, not content, and a client whose session is
# gone re-POSTs and re-sends. Nothing else is in flight to lose.
#
# `docker run --rm qits/artifacts:latest` therefore still dies before the HTTP listener, and for a
# better reason than it used to:
#
#   FlywaySqlUnableToConnectToDbException: ... Could not expand value QITS_RESOURCE_DB_URL
#
# The datasource maps the platform's generic resource contract with NO defaults:
#
#   QITS_RESOURCE_DB_URL        jdbc:postgresql://<host>:5432/<database>
#   QITS_RESOURCE_DB_USERNAME
#   QITS_RESOURCE_DB_PASSWORD
#
# qits-platform-deployments injects all three — it creates the role and the database on the tier's
# postgres before the successor container starts, driven by the `resources:` declaration in this
# repository's own deployment spec. Nothing about those names is artifacts-specific, which is the
# point: the application maps them in its own config and the deployer stays framework-agnostic.
#
# THE REFUSAL IS THE FEATURE. An unset variable leaves the expressions unresolvable and the process
# dies naming the missing one, rather than opening some fallback store nobody meant. The image used
# to ship an H2 file url under ${user.home}, which was precisely such a fallback and failed in the
# ugliest available way — UID 1001 has no /etc/passwd entry in ubi-minimal and a native image
# resolves user.home through getpwuid, so the url came out as `jdbc:h2:file:?/.qits/...`. A container
# that came up healthy on an ephemeral copy is the failure that hides; one that refuses to start is
# the failure you see.
#
# READINESS IS TIED TO THAT DATABASE, DELIBERATELY. `quarkus.datasource.health.enabled=true` is
# spelled out in service/src/main/resources/application.properties, which departs from the platform's
# "readiness independent of external dependencies" stance — see the comment there. Postgres is not an
# external dependency of this service, it is the store, and a container that reported READY without it
# is one the deployer's health gate would cut over onto: the registry every build pulls from, swapped
# for one that answers 500 to everything.
#
# WHAT ABOUT THE ONE-TIME COPY. Moving a live deployment's H2 rows and blob files into PostgreSQL is
# an OPS TOOL run once against both stores, not this image's boot path: a boot that migrated data
# would have to be given two databases, would run on every restart, and would put a data conversion
# behind a health check. This image only ever meets a database that is empty or that this lineage
# built.
#
# The platform's public domain; the release recipes pass --opt build-arg:QITS_DOMAIN. Global
# (declared above the first FROM) so every FROM line below can read it.
ARG QITS_DOMAIN=wohlben.eu

# --- stage `build`: native-compile ----------------------------------------------------------------
# The builder JDK MUST be 25: native-image cannot read bytecode newer than its own JDK, and this
# project targets release 25.
#
# `mirror.qits.$QITS_DOMAIN/quay/…` is qits-mirror's pull-through mirror of quay.io: the
# first build fetches the image from upstream and caches it, every later build is served from local
# disk. The tag is upstream's, unchanged — the mirror revalidates it, so `jdk-25` still moves when
# quay moves it.
FROM mirror.qits.${QITS_DOMAIN}/quay/quarkus/ubi9-quarkus-mandrel-builder-image:jdk-25 AS build
USER root
WORKDIR /src

# Fetch the Maven distribution first, keyed only on the wrapper files, so a source-only change does
# not re-download it.
COPY mvnw .
COPY .mvn/ .mvn/
RUN ./mvnw --version

# The whole reactor, not a module list. `service` depends on `artifacts`, a 1.0.0-SNAPSHOT this repo
# never publishes (no distributionManagement, no <repositories>), so a builder container with an
# empty ~/.m2 has nowhere else to get it — the sources have to be in the context. Copying module by
# module would mean editing this file every time one is added, and forgetting to would fail the
# build with an unresolved dependency rather than anything that names the real cause.
# `.dockerignore` is what keeps this cheap — without it this line drags in the ~250 MB of target/
# already sitting here.
COPY . .

#
# -Dnative flips quarkus.native.enabled (the `native` profile lives in service/pom.xml — only that
# module is an application). Cap native-image RAM so the build is deterministic on small machines.
#
# Tests are skipped because they are not skippable HERE: GitHostTest shells `git init`/`git clone
# --bare` to seed its origins, and the `native` profile flips skipITs so PackagedProcessIT would
# launch the freshly built binary as a second process inside this stage. `./mvnw verify -Dnative` on
# a clone is the gate for both.
#
# `-pl service -am` builds the app and its dependency closure, not the whole reactor. That is not a
# module list — it names the one module this image ships, which the COPY below already names anyway,
# so nothing is gained by leaving it out. What it buys: this repo will publish libraries as well as
# an image, and a reactor then holds modules that exist for consumers rather than for the binary. On
# a whole-reactor build a compile error in one of those would block deploying this service, and build
# time would grow with the published surface instead of with the app. The image build should depend
# on exactly what the image contains.
# --- and where the two qits jars and Maven Central come from --------------------------------------
# Both platform hosts are code plus one input, the public domain:
#
#   https://registry.qits.$QITS_DOMAIN/artifacts/maven/maven   hosted Maven (qits-artifacts, this
#                                                                service)
#   https://mirror.qits.$QITS_DOMAIN/mirror/maven/central      Maven Central cache (qits-mirror)
#
# The RUN below derives both and exports them for that RUN alone; `.qits-maven-settings.xml` reads
# them as ${env.…}, mirroring the `qits-maven` repository id onto the first and Central onto the
# second. The CI recipe passes QITS_DOMAIN; the default is the live platform's.
ARG QITS_DOMAIN=wohlben.eu
#
# --- and how Maven authenticates ------------------------------------------------------------------
# Both hosts answer 401 anonymously, so every build that resolves through them needs a credential.
# The two secret mounts put the CI run's commissioned client into THIS `RUN`'s environment and
# nowhere else — not a layer, not the image history. That is the whole reason they are not build
# args: this image is pullable, and a build arg is recorded where anyone who pulls it can read it.
# `.qits-maven-settings.xml` presents them as the username and password of both mirrors.
#
# FILE FORM, NOT `env=`. The mounts are bare (`/run/secrets/<id>`, read into the command's own
# environment by the `cat`s below) rather than the `env=` mount form they used to be. `env=` needs a
# dockerfile frontend that supports it, and under the platform's own buildkitd the frontend is the
# BUILDER's to pick, not this file's; the bare file mount is served identically by every frontend
# version. See qits-buildkit-plan.md in the wrapper.
#
# Absent secrets leave both variables empty — the `|| true` — so a hand build without them still
# starts, and fails at the first 401 with Maven naming the host. Pass your own client to build by
# hand: `--secret id=qits-client-id,env=… --secret id=qits-client-secret,env=…`.
#
# --- the Maven cache (qits-3025) ------------------------------------------------------------------
# Downloads are kept between builds in a cache mount, so a build fetches only what is new. The local
# repository is SPLIT: downloads go to `repository/cached/` (the mount, shared by every build on the
# node) and anything this build installs goes to `repository/installed/`, which is not mounted and
# is thrown away with the layer. So nothing a build installs can reach the shared cache.
# Builds on one node use the mount at the same time, so the resolver takes file locks, kept inside
# the mount so that all builds see the same lock files. Timeouts are in `.mvn/maven.config`.
# This is temporary: the shared cache goes again when the node Maven mirror lands (qits-3027).
RUN --mount=type=secret,id=qits-client-id \
    --mount=type=secret,id=qits-client-secret \
    --mount=type=cache,id=qits-maven-cached,target=/root/.m2/repository/cached \
    export QITS_MAVEN_AUTH_USR="$(cat /run/secrets/qits-client-id 2>/dev/null || true)"; \
    export QITS_MAVEN_AUTH_PSW="$(cat /run/secrets/qits-client-secret 2>/dev/null || true)"; \
    export QITS_MAVEN_REPOSITORY_URL="https://registry.qits.$QITS_DOMAIN/artifacts/maven/maven"; \
    export QITS_MAVEN_CENTRAL_URL="https://mirror.qits.$QITS_DOMAIN/mirror/maven/central"; \
    ./mvnw -B -ntp -s .qits-maven-settings.xml -pl service -am package -Dnative -DskipTests \
      -Daether.enhancedLocalRepository.split=true \
      -Daether.enhancedLocalRepository.splitRemoteRepository=true \
      -Daether.syncContext.named.factory=file-lock \
      -Daether.syncContext.named.nameMapper=file-gav \
      -Daether.syncContext.named.basedir.locksDir=/root/.m2/repository/cached/.locks \
      -Dqits.maven.repository.url="$QITS_MAVEN_REPOSITORY_URL" \
      -Dquarkus.native.native-image-xmx=4g \
      org.cyclonedx:cyclonedx-maven-plugin:2.9.1:makeBom \
      -DoutputFormat=json -DoutputName=sbom -DschemaVersion=1.6 \
      -Dcyclonedx.skipNotDeployed=false
# cyclonedx.skipNotDeployed=false is LOAD-BEARING, measured on the first release (2026.902.45658):
# the service module skips maven-deploy — it ships as this image, not as a jar — and the plugin
# SKIPS deploy-skipping modules by default, with a green build and one INFO line. The sbom stage's
# COPY then fails on a file nothing wrote. The property spelling matters too: the bare
# -DskipNotDeployed=false is silently ignored; only the cyclonedx.-prefixed one reaches the plugin.

# --- sbom -----------------------------------------------------------------------------------------
# The service module's CycloneDX document, exported so the release step can PUT it to the store the
# image itself serves. A stage rather than a layer of the runtime image, and BEFORE the runtime
# stage on purpose: the last stage is what a plain `docker build` builds, and that must stay the
# image. The release step reaches this one with `--opt target=sbom --output type=local` using the
# SAME build-args and secrets as the image build, so every layer above is a cache hit and the export
# costs seconds. `makeBom` rides on the mvnw invocation above rather than a second one, for the same
# cache reason — one RUN, one layer, one truth.
FROM scratch AS sbom
COPY --from=build /src/service/target/sbom.json /sbom.json

# --- runtime --------------------------------------------------------------------------------------
# `mirror.qits.$QITS_DOMAIN/redhat/…` is the same mirror, pointed at registry.access.redhat.com.
FROM mirror.qits.${QITS_DOMAIN}/redhat/ubi9/ubi-minimal:9.6
WORKDIR /work

# `quarkus.package.output-name` names the binary `qits-artifacts` (no -runner suffix), so the process
# is identifiable in `ps`/`docker top`. That name is spelled a third time in service/pom.xml as
# failsafe's `native.image.path`; all three move together.
COPY --from=build --chown=1001:root /src/service/target/qits-artifacts /work/qits-artifacts
COPY docker/entrypoint.sh /work/entrypoint.sh
RUN chmod +x /work/qits-artifacts /work/entrypoint.sh

# NO VOLUME, NO /data, NO OWNERSHIP FIXUP. There used to be a mount point here, created and chowned
# so a fresh named volume would inherit the ownership; the blob directory it existed for is gone, so
# the directory, its chown and the deployment's -v are all gone with it. A `/data` this image still
# made would be an empty directory an operator would eventually mount something into.
#
# Nothing about the store is named here either: the QITS_RESOURCE_DB_* triple belongs to the
# deployment, and this image refuses to start until one supplies it.

# One port for all of it — /artifacts/api/** (JAX-RS), /artifacts/q/** (openapi, swagger-ui) and the
# five raw Vert.x route stacks are one process, not several listeners. 443 is the same process too,
# served only with `tls: wildcard` (qits-3260, the README's "Direct ingress"). uid 1001 binds it with
# no capability: Docker sets net.ipv4.ip_unprivileged_port_start=0 in every container with its own
# network namespace, swarm tasks included.
EXPOSE 8080 443
USER 1001

# The entrypoint caps heap and direct memory (qits-3558) and execs the binary with
# -Dquarkus.http.host=0.0.0.0: Quarkus binds 127.0.0.1 outside dev mode, which inside a container
# means nothing can reach it — not the gateway, not a peer on qits-net.
ENTRYPOINT ["/work/entrypoint.sh"]
