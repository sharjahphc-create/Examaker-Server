plugins {
  alias(libs.plugins.kotlin.jvm)
  alias(libs.plugins.kotlin.serialization)
  application
}

kotlin {
  jvmToolchain(11)
}

application {
  mainClass.set("com.exammaker.loadtest.LoadTestMainKt")
}

dependencies {
  implementation(project(":engine"))
  implementation(libs.kotlinx.coroutines.core)
  implementation(libs.kotlinx.serialization.json)
  implementation(libs.okhttp)

  testImplementation(libs.junit)
  testImplementation(libs.kotlinx.coroutines.test)
  testImplementation(libs.ktor.server.core)
  testImplementation(libs.ktor.server.netty)
  testImplementation(libs.ktor.server.websockets)
  testImplementation(libs.ktor.server.content.negotiation)
  testImplementation(libs.ktor.serialization.kotlinx.json)
  testImplementation(libs.ktor.server.status.pages)
}
