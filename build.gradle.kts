import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    kotlin("jvm") version "2.4.21"
    id("org.jetbrains.dokka-javadoc") version "2.3.1"
    `java-library`
    `maven-publish`
}

group = "com.avatcado"

version = "0.1.0"

repositories {
    if (!providers.gradleProperty("localCore").isPresent) {
        exclusiveContent {
            forRepository { maven { url = uri("https://www.avatcado.com/maven") } }
            filter { includeGroup("com.avatcado") }
        }
    }
    mavenCentral()
}

val ktfmt by configurations.creating

dependencies {
    implementation("com.avatcado:avatcado-jvm-core:0.1.0")
    api("org.jetbrains.kotlinx:kotlinx-coroutines-core:1.11.0")
    ktfmt("com.facebook:ktfmt:0.64")
    testImplementation(kotlin("test-junit5"))
    testImplementation(platform("org.junit:junit-bom:5.13.4"))
    testRuntimeOnly("org.junit.jupiter:junit-jupiter-engine")
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
}

kotlin {
    explicitApi()
    @OptIn(org.jetbrains.kotlin.gradle.dsl.abi.ExperimentalAbiValidation::class) abiValidation()
    compilerOptions {
        jvmTarget.set(JvmTarget.JVM_17)
        freeCompilerArgs.add("-Xjdk-release=17")
        allWarningsAsErrors.set(true)
    }
}

listOf(
        "compileClasspath",
        "runtimeClasspath",
        "testCompileClasspath",
        "testRuntimeClasspath",
        "ktfmt",
    )
    .forEach { configurations.named(it) { resolutionStrategy.activateDependencyLocking() } }

java {
    sourceCompatibility = JavaVersion.VERSION_17
    targetCompatibility = JavaVersion.VERSION_17
    withSourcesJar()
}

dokka {
    dokkaPublications.configureEach { offlineMode.set(true) }
    dokkaSourceSets.configureEach { jdkVersion.set(17) }
}

val javadocJar by
    tasks.registering(Jar::class) {
        archiveClassifier.set("javadoc")
        from(tasks.dokkaGeneratePublicationJavadoc.flatMap { it.outputDirectory })
    }

tasks.withType<Jar>().configureEach {
    from("LICENSE") { into("META-INF") }
    isPreserveFileTimestamps = false
    isReproducibleFileOrder = true
}

publishing {
    publications {
        create<MavenPublication>("sdk") {
            from(components["java"])
            artifact(javadocJar)
            pom {
                name.set("Avatcado for Kotlin")
                description.set(
                    "Suspending client for Avatcado VAT, GST, EORI, rates and webhooks."
                )
                url.set("https://github.com/avatcado/avatcado-kotlin")
                licenses {
                    license {
                        name.set("MIT License")
                        url.set("https://opensource.org/license/mit")
                    }
                }
                developers {
                    developer {
                        id.set("remcodejongh")
                        name.set("Remco de Jongh")
                    }
                }
                scm {
                    connection.set("scm:git:https://github.com/avatcado/avatcado-kotlin.git")
                    developerConnection.set(
                        "scm:git:ssh://git@github.com/avatcado/avatcado-kotlin.git"
                    )
                    url.set("https://github.com/avatcado/avatcado-kotlin")
                }
            }
        }
    }
    repositories {
        maven {
            name = "verification"
            url = layout.buildDirectory.dir("repository").get().asFile.toURI()
        }
    }
}

val kotlinFiles =
    fileTree(projectDir) {
        include(
            "src/**/*.kt",
            "tests/**/*.kt",
            "examples/**/*.kt",
            "examples/**/*.gradle.kts",
            "*.gradle.kts",
        )
        exclude("**/build/**", "**/.gradle/**")
    }

fun registerFormatTask(name: String, checkOnly: Boolean) =
    tasks.register<JavaExec>(name) {
        classpath = ktfmt
        mainClass.set("com.facebook.ktfmt.cli.Main")
        args("--kotlinlang-style")
        if (checkOnly) args("--dry-run", "--set-exit-if-changed")
        args(kotlinFiles.files.sorted().map { it.relativeTo(projectDir).path })
    }

registerFormatTask("format", false)

val checkFormat = registerFormatTask("checkFormat", true)

tasks.check { dependsOn(checkFormat) }

tasks.test {
    useJUnitPlatform()
    inputs.file("tests/fixtures/contract-v1.json")
}

// Keep the integration runner and test dependencies out of the customer artifact.
val gatewayJar by
    tasks.registering(Jar::class) {
        archiveClassifier.set("gateway")
        from(sourceSets.test.get().output) { include("com/avatcado/gateway/**") }
    }

val gatewayDependencies by
    tasks.registering(Sync::class) {
        from(tasks.jar)
        from(configurations.runtimeClasspath)
        into(layout.buildDirectory.dir("gateway/lib"))
    }

val gatewayClasspath = files(gatewayJar, gatewayDependencies)

tasks.test {
    dependsOn(gatewayClasspath)
    inputs
        .files(gatewayClasspath)
        .withPropertyName("gateway")
        .withNormalizer(ClasspathNormalizer::class)
    doFirst {
        systemProperty("gateway.cp", gatewayClasspath.asPath + "/*")
    }
}
