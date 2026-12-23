pluginManagement { repositories { google(); mavenCentral(); gradlePluginPortal() } }
dependencyResolutionManagement { repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        google()
        mavenCentral()
        exclusiveContent {
            forRepository { maven("https://storage.googleapis.com/download.flutter.io") }
            filter { includeGroup("io.flutter") }
        }
    } }
rootProject.name = "Tanuki"
include(":app")
