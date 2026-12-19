# Stage 1: Build React frontend
FROM registry.access.redhat.com/ubi9/nodejs-20:latest AS frontend-build
USER 0
WORKDIR /app/frontend
COPY frontend/package.json frontend/package-lock.json* ./
RUN npm install --legacy-peer-deps
COPY frontend/ ./
# Build outputs to ../src/main/resources/META-INF/resources via vite config
RUN npm run build

# Stage 2: Build Quarkus backend
FROM registry.access.redhat.com/ubi9/openjdk-21:latest AS backend-build
USER 0
WORKDIR /app
COPY pom.xml ./
RUN mvn dependency:go-offline -B
COPY src/ ./src/
# Copy the built frontend into the resources directory
COPY --from=frontend-build /app/src/main/resources/META-INF/resources ./src/main/resources/META-INF/resources/
RUN mvn package -DskipTests -B && \
    mv target/quarkus-app /app/quarkus-app

# Stage 3: Runtime
FROM registry.access.redhat.com/ubi9/openjdk-21-runtime:latest
USER 0
RUN microdnf install -y findutils && microdnf clean all
USER 185
WORKDIR /app
COPY --from=backend-build /app/quarkus-app ./
ENV JAVA_OPTS_APPEND="-Dquarkus.http.host=0.0.0.0"
EXPOSE 8080
ENTRYPOINT ["java", "-jar", "quarkus-run.jar"]
