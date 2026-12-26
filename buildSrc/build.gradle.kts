plugins {
    kotlin("jvm") version "2.4.21"
}

repositories {
    mavenCentral()
}

dependencies {
    compileOnly(gradleApi())
    implementation(localGroovy())
    implementation("com.squareup.okhttp3:okhttp:5.5.1")
    testImplementation(gradleApi())
    testImplementation(kotlin("test"))
}
