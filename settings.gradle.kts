pluginManagement {
    repositories { google(); mavenCentral(); gradlePluginPortal() }
}
dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        google(); mavenCentral()
        // JediTerm (the desktop terminal) is published only here.
        maven("https://packages.jetbrains.team/maven/p/ij/intellij-dependencies") { content { includeGroup("org.jetbrains.jediterm") } }
    }
}
rootProject.name = "PocketADE"
include(":app")
