FROM eclipse-temurin:21-jre-jammy@sha256:c49679030e6d840bd2ec87f6f0fe4bef44f788db4b80128c2b09f71563aa1a7f

# The empty named volume inherits the owner and mode on first mount.
RUN install -d -o 10001 -g 10001 -m 0700 /state
WORKDIR /opt/assistant
COPY --chmod=0444 target/personal-assistant-*.jar app.jar
USER 10001:10001
ENTRYPOINT ["sh", "-ec", "umask 0007 && exec java -jar app.jar"]
