plugins {
  kotlin("jvm") version "2.2.20"
}

repositories {
  mavenCentral()
}

dependencies {
  testImplementation(kotlin("test-junit5"))
  testImplementation("org.junit.jupiter:junit-jupiter:5.11.4")
  testRuntimeOnly("org.junit.platform:junit-platform-launcher:1.11.4")
}

kotlin {
  jvmToolchain(21)
}

tasks.test {
  useJUnitPlatform()
  outputs.upToDateWhen { false }
  inputs.dir("../../shared-tests").withPropertyName("sharedTests")
  systemProperty("sharedTestsDir", file("../../shared-tests").absolutePath)
  testLogging {
    events("passed", "failed")
    exceptionFormat = org.gradle.api.tasks.testing.logging.TestExceptionFormat.FULL
  }
}
