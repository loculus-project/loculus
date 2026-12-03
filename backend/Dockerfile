# Keep the Java version in sync with the other Java versions (backend/build.gradle, CI workflows)
# Pinned to an exact JDK release: the image build is skipped when nothing under backend/ changes,
# so a floating tag can leave a fixed JDK unbuilt. Dependabot bumps this pin.
FROM eclipse-temurin:27.0.1.1_4-jre-alpine

WORKDIR /app

COPY build/libs/backend.jar app.jar
COPY entrypoint.sh entrypoint.sh
RUN chmod +x entrypoint.sh

EXPOSE 8079

ENTRYPOINT ["./entrypoint.sh"]
