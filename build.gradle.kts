import java.time.ZoneId
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.net.InetAddress
import com.github.jengelman.gradle.plugins.shadow.tasks.ShadowJar

plugins {
    java
    application
    groovy
    id("com.gradleup.shadow") version "9.6.1"
    id("io.github.ben-manes.versions") version "0.67.0"
}

repositories {
    mavenCentral()
}

java.sourceCompatibility = JavaVersion.VERSION_25
java.targetCompatibility = JavaVersion.VERSION_25


val buildTime = ZonedDateTime.now(ZoneId.of("UTC")).format(DateTimeFormatter.ISO_ZONED_DATE_TIME)
val builtBy = InetAddress.getLocalHost().hostName

dependencies {
    implementation("io.dropwizard:dropwizard-core:${property("dropwizard")}")
    implementation("io.dropwizard.modules:dropwizard-cassandra:${property("dropwizardModule")}")
    implementation("org.apache.cassandra:java-driver-mapper-runtime:${property("cassandraDriver")}")
    annotationProcessor("org.apache.cassandra:java-driver-mapper-processor:${property("cassandraDriver")}")
    implementation("at.yawk.lz4:lz4-java:1.17.1")
    implementation(platform("ru.vyarus.guicey:guicey-bom:8.0.2"))

    implementation ("ru.vyarus:dropwizard-guicey")
    testImplementation("io.dropwizard:dropwizard-testing:${property("dropwizard")}")
    testImplementation("org.hamcrest:hamcrest:${property("hamcrest")}")
    testImplementation("io.rest-assured:rest-assured:${property("restAssured")}")
    testImplementation("io.rest-assured:json-path-gpath:${property("restAssured")}") // REST Assured 7+: path engine is separate
    testImplementation(platform("org.junit:junit-bom:${property("junit")}"))
    testImplementation("org.junit.jupiter:junit-jupiter")
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
    testImplementation("org.testcontainers:testcontainers-cassandra:2.0.5")

    // Add JUnit Vintage engine if you have JUnit 3 or 4 tests you want to run
    // testRuntimeOnly("org.junit.vintage:junit-vintage-engine") // Uncomment if needed
}

// org.lz4:lz4-java is unmaintained (CVE-2025-12183, CVE-2025-66566); the Cassandra driver pulls it in
// transitively, so redirect it to the maintained drop-in fork (same net.jpountz packages).
// The Cassandra Java driver moved from com.datastax.oss (last release 4.17.0) to org.apache.cassandra
// (same Java packages). dropwizard-cassandra 4.0.0 still depends on the old coordinates, so redirect them
// until a dropwizard-cassandra release uses the Apache driver.
val apacheDriverModules = listOf("java-driver-core", "java-driver-query-builder", "java-driver-mapper-runtime")
configurations.all {
    resolutionStrategy.dependencySubstitution {
        substitute(module("org.lz4:lz4-java")).using(module("at.yawk.lz4:lz4-java:1.17.1"))
        apacheDriverModules.forEach { name ->
            substitute(module("com.datastax.oss:$name"))
                .using(module("org.apache.cassandra:$name:${property("cassandraDriver")}"))
                .because("Cassandra Java driver moved to org.apache.cassandra")
        }
    }
}

tasks.named<com.github.benmanes.gradle.versions.updates.DependencyUpdatesTask>("dependencyUpdates") {
    rejectVersionIf { candidate.version.contains(Regex("(?i)(alpha|beta|rc|cr|m\\d+|milestone|preview|snapshot)")) }
}

application {
    mainClass.set("com.knoma.web.WebApp")
}

tasks.withType<JavaCompile> {
//     options.compilerArgs.addAll(listOf("-Xlint:all", "-Werror"))
}

tasks.withType<Test> {
    useJUnitPlatform()
}

tasks.named<ShadowJar>("shadowJar") {
    duplicatesStrategy = DuplicatesStrategy.INCLUDE
    transform(com.github.jengelman.gradle.plugins.shadow.transformers.ServiceFileTransformer::class.java)

    mergeServiceFiles()
    exclude("META-INF/*.DSA", "META-INF/*.RSA", "META-INF/*.SF")
    manifest {
        attributes["Implementation-Title"] = rootProject.name
        attributes["Implementation-Version"] = rootProject.version
        attributes["Implementation-Vendor-Id"] = rootProject.group
        attributes["Build-Time"] = buildTime
        attributes["Built-By"] = builtBy
        attributes["Created-By"] = "Gradle " + gradle.gradleVersion
        attributes["Main-Class"] = application.mainClass.get()
    }
}

tasks.named<Jar>("jar") {
    enabled = false
}

tasks.named<JavaExec>("run") {
    args = listOf("server", "config.yml")
}

tasks.named("assemble") {
    dependsOn("shadowJar")
}