FROM eclipse-temurin:17-jdk
WORKDIR /app
COPY Server.java index.html ./
RUN javac Server.java && useradd -m runner
USER runner
CMD ["java", "-Xmx128m", "Server"]
