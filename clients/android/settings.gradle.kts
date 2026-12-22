pluginManagement { repositories { google(); mavenCentral(); gradlePluginPortal() } }
dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories { google(); mavenCentral() }
}
rootProject.name = "GoreeCloudNotify"
include(":app")
include(":gc-ui-compose")
project(":gc-ui-compose").projectDir = file("vendor/gc-ui/gc-ui-compose")
