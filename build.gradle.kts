plugins {
    java
}

group = "auction"
version = "0.1.0"

java {
    toolchain.languageVersion = JavaLanguageVersion.of(25)
}

repositories {
    mavenCentral()
    maven("https://repo.papermc.io/repository/maven-public/")
}

// The server downloads these two at startup, see "libraries" in plugin.yml. Keep the versions equal.
val hikari = "com.zaxxer:HikariCP:7.1.0"
val mariadb = "org.mariadb.jdbc:mariadb-java-client:3.5.11"

dependencies {
    compileOnly("dev.folia:folia-api:26.3.build.31-stable")
    compileOnly(hikari)
    compileOnly(mariadb)

    testImplementation(hikari)
    testImplementation(mariadb)
    testImplementation("org.junit.jupiter:junit-jupiter:6.1.3")
    testRuntimeOnly("org.junit.platform:junit-platform-launcher:6.1.3")
    testRuntimeOnly("org.slf4j:slf4j-simple:2.0.17")
}

tasks.withType<JavaCompile>().configureEach {
    options.encoding = "UTF-8"
}

tasks.test {
    useJUnitPlatform()
    // The tests check a live database, so an old result says nothing.
    outputs.upToDateWhen { false }
    systemProperty("org.slf4j.simpleLogger.defaultLogLevel", "warn")
    testLogging {
        events("passed", "failed", "skipped")
    }
}
