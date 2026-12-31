buildscript {
    val arToken: String? = providers.gradleProperty("artifactRegistryToken")
        .orElse(providers.environmentVariable("ARTIFACT_REGISTRY_TOKEN"))
        .orNull
        ?.takeIf { it.isNotBlank() }

    repositories {
        val localArMirror = file("${System.getProperty("user.home")}/.cache/ggp/ar-m2-mirror")
        if (localArMirror.isDirectory) {
            maven {
                name = "localArMirror"
                url = localArMirror.toURI()
            }
        }
        if (arToken != null) {
            maven {
                name = "arMavenCentralCache"
                url = uri("https://us-central1-maven.pkg.dev/ggp-database/maven-central-cache")
                credentials {
                    username = "oauth2accesstoken"
                    password = arToken
                }
            }
        }
        mavenCentral()
    }
    dependencies {
        classpath("com.gradleup.shadow:shadow-gradle-plugin:8.3.5")
    }
}

plugins {
    java
    application
}

apply(plugin = "com.gradleup.shadow")

group = "org.ggp"
version = "2.0.0"

java {
    toolchain {
        languageVersion.set(JavaLanguageVersion.of(21))
    }
}

application {
    mainClass.set("org.ggp.repository.RepositoryServer")
}

val arToken: String? = providers.gradleProperty("artifactRegistryToken")
    .orElse(providers.environmentVariable("ARTIFACT_REGISTRY_TOKEN"))
    .orNull
    ?.takeIf { it.isNotBlank() }

repositories {
    mavenLocal {
        content {
            includeGroup("org.ggp")
        }
    }
    val localArMirror = file("${System.getProperty("user.home")}/.cache/ggp/ar-m2-mirror")
    if (localArMirror.isDirectory) {
        maven {
            name = "localArMirror"
            url = localArMirror.toURI()
        }
    }
    if (arToken != null) {
        maven {
            name = "arGgpMaven"
            url = uri("https://us-central1-maven.pkg.dev/ggp-database/ggp-maven")
            credentials {
                username = "oauth2accesstoken"
                password = arToken
            }
        }
        maven {
            name = "arMavenCentralCache"
            url = uri("https://us-central1-maven.pkg.dev/ggp-database/maven-central-cache")
            credentials {
                username = "oauth2accesstoken"
                password = arToken
            }
        }
    }
    mavenCentral()
}

configurations.configureEach {
    exclude(group = "io.grpc", module = "grpc-xds")
    exclude(group = "io.grpc", module = "grpc-netty-shaded")
    exclude(group = "io.grpc", module = "grpc-services")
    exclude(group = "io.grpc", module = "grpc-alts")
    exclude(group = "io.grpc", module = "grpc-googleapis")
    exclude(group = "org.conscrypt", module = "conscrypt-openjdk-uber")
    exclude(group = "com.google.cloud", module = "google-cloud-firestore")
    exclude(group = "com.google.cloud", module = "google-cloud-monitoring")
}

dependencies {
    implementation("org.ggp:ggp-cloud-common:2.1.0")
    implementation("io.javalin:javalin:6.7.0")
    implementation("ch.qos.logback:logback-classic:1.5.38")

    testImplementation("org.junit.jupiter:junit-jupiter:5.14.5")
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
}

tasks.withType<JavaCompile>().configureEach {
    options.encoding = "UTF-8"
    options.release.set(21)
    options.compilerArgs.addAll(listOf("-Xlint:deprecation", "-Xlint:unchecked"))
}

tasks.test {
    useJUnitPlatform()
    testLogging {
        events("passed", "skipped", "failed")
        exceptionFormat = org.gradle.api.tasks.testing.logging.TestExceptionFormat.FULL
    }
}

val shadowJar = tasks.named<com.github.jengelman.gradle.plugins.shadow.tasks.ShadowJar>("shadowJar") {
    archiveFileName.set("ggp-repository-2.0.0.jar")
    manifest {
        attributes["Main-Class"] = "org.ggp.repository.RepositoryServer"
    }
    mergeServiceFiles()
}

val packageWarRootZip = tasks.register<Zip>("packageWarRootZip") {
    archiveFileName.set("war-root.zip")
    destinationDirectory.set(layout.buildDirectory.dir("war-root"))
    entryCompression = ZipEntryCompression.STORED
    isPreserveFileTimestamps = false
    isReproducibleFileOrder = true
    from("war/root") {
        exclude("disabled_games/**")
    }
}

tasks.register<Sync>("stageRuntime") {
    dependsOn(tasks.jar, packageWarRootZip)
    into(layout.buildDirectory.dir("runtime"))
    from(tasks.jar.flatMap { it.archiveFile }) {
        rename { "app.jar" }
    }
    from(configurations.runtimeClasspath) {
        into("libs")
    }
    from(packageWarRootZip)
}

tasks.named("build") {
    dependsOn(shadowJar)
}
