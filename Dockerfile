# Visionary VLite, run headless.
#
# The vendor jar embeds Tomcat 7.0.57 (2014) and is built against JDK 8, so the
# runtime is pinned to a Java 8 JRE. Tomcat 7 pokes at JDK internals that were
# sealed off in Java 9+; newer JREs fail at JSP-compile time, not at startup.

FROM eclipse-temurin:8-jdk-jammy AS build
WORKDIR /build
# Whatever VLite release is sitting in vendor/. Upgrading is a file swap, so the
# build must not hardcode a version -- but it must refuse to guess between two.
COPY vendor/ vendor/
RUN set -eu; \
    n="$(ls -1 vendor/*.jar 2>/dev/null | wc -l)"; \
    if [ "$n" -ne 1 ]; then \
      echo "ERROR: expected exactly one VLite jar in vendor/, found $n"; \
      ls -1 vendor/ 2>/dev/null; exit 1; \
    fi; \
    cp vendor/*.jar vlite.jar
COPY src/Boot.java .
RUN mkdir classes && javac -cp vlite.jar -d classes Boot.java

FROM eclipse-temurin:8-jre-jammy
LABEL org.opencontainers.image.title="Visionary VLite" \
      org.opencontainers.image.description="Headless VLite AVoIP routing and bulk firmware server"

RUN useradd --uid 10001 --create-home --home-dir /data vlite

COPY --from=build /build/vlite.jar   /opt/vlite/vlite.jar
COPY --from=build /build/classes     /opt/vlite/classes

# Working dir must be writable: VLite keeps presets in ./Presets, unpacks the
# bundled device firmware to ./firmware_E and ./firmware_D, and Tomcat puts its
# JSP work directory in ./tomcat.<port>.
WORKDIR /data
USER vlite

ENV VLITE_PORT=8080

EXPOSE 8080/tcp
# Multicast discovery: sends to 226.1.2.20:8000, devices answer unicast to the
# ephemeral source port on the selected interface's address.

ENTRYPOINT ["java", "-cp", "/opt/vlite/classes:/opt/vlite/vlite.jar", "Boot"]
