plugins {
    kotlin("jvm") version "2.5.0"
    application
}

repositories {
    if (!providers.gradleProperty("localCore").isPresent) {
        exclusiveContent {
            forRepository { maven { url = uri("https://www.avatcado.com/maven") } }
            filter { includeGroup("com.avatcado") }
        }
    }
    mavenCentral()
}

dependencies { implementation("com.avatcado:avatcado-kotlin:0.1.0") }

application { mainClass.set("checkout.MainKt") }
