plugins {
    kotlin("jvm") version "2.4.21"
    application
}

repositories { mavenCentral() }

dependencies { implementation("com.avatcado:avatcado-kotlin:0.1.0") }

application { mainClass.set("checkout.MainKt") }
