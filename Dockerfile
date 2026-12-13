ARG GRAALVM_IMAGE=ghcr.io/graalvm/jdk-community:25i5-25.0.5.0.3-ol9
ARG MAVEN_PROFILES=

FROM ${GRAALVM_IMAGE} AS build
ARG MAVEN_PROFILES

RUN microdnf install -y maven \
    && microdnf clean all

WORKDIR /src
COPY pom.xml ./
COPY jvk-api/ ./jvk-api/
COPY core/ ./core/
COPY guest-bootstrap/ ./guest-bootstrap/
COPY jbox/ ./jbox/
COPY runtime/ ./runtime/
COPY dist/ ./dist/
RUN if [ -n "${MAVEN_PROFILES}" ]; then \
      mvn -B -ntp -P"${MAVEN_PROFILES}" package \
      && mkdir -p /out \
      && cp -a dist/target/truffleshell/. /out/; \
    else \
      mvn -B -ntp package \
      && mkdir -p /out \
      && cp runtime/target/truffleshell.jar /out/truffleshell.jar; \
    fi

FROM ${GRAALVM_IMAGE} AS runtime

RUN useradd --create-home --uid 1000 --user-group truffleshell \
    && mkdir -p /opt/truffleshell /workspace \
    && chown truffleshell:truffleshell /workspace

COPY --from=build /out/ /opt/truffleshell/
COPY LICENSE /opt/truffleshell/LICENSE

ENV HOME=/home/truffleshell
USER truffleshell
WORKDIR /workspace
ENTRYPOINT ["java", "-jar", "/opt/truffleshell/truffleshell.jar"]
