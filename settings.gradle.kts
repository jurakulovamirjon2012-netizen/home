pluginManagement {
    repositories {
        google()
        maven { url = uri("https://maven-central.storage-download.googleapis.com/maven2/") }  // Google's mirror of Maven Central: used when repo.maven.apache.org answers 429
        mavenCentral()
        gradlePluginPortal()
    }
}
dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        google()
        maven { url = uri("https://maven-central.storage-download.googleapis.com/maven2/") }
        mavenCentral()
    }
}
rootProject.name = "SmartHomePro"
include(":app")        // Main App (Ultron assistant + phonebook + WebRTC calling)
include(":receiver")   // Receiver App (unique number, single paired Main App, command executor)
include(":callcore")   // Shared WebRTC + Firebase signaling library used by both apps
