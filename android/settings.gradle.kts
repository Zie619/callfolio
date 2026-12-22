import java.net.URI
import java.security.MessageDigest

pluginManagement { repositories { google(); mavenCentral(); gradlePluginPortal() } }
dependencyResolutionManagement {
    repositoriesMode = RepositoriesMode.FAIL_ON_PROJECT_REPOS
    repositories { google(); mavenCentral() }
}
rootProject.name = "Callfolio"
include(":app")

// sherpa-onnx (Whisper and speaker separation on the phone) is published on GitHub, not on Maven.
// It is fetched once and has to match this exact checksum.
val sherpa = file("app/libs/sherpa-onnx-2.0.4.aar")
if (!sherpa.exists()) {
    val bytes = URI("https://github.com/k2-fsa/sherpa-onnx/releases/download/v2.0.4/sherpa-onnx-2.0.4.aar").toURL().readBytes()
    val sum = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
    check(sum == "1a0408dd0b315e20c2f7a340476c56e5581e923f44e0dc38e9f7750640905efc") { "sherpa-onnx does not match its checksum: $sum" }
    sherpa.parentFile.mkdirs()
    sherpa.writeBytes(bytes)
}
