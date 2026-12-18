pluginManagement {
    repositories { mavenCentral(); gradlePluginPortal() }
}
dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories { mavenCentral(); google { content { includeGroupByRegex("androidx[.].*") } } }
}
rootProject.name = "thysttv-desktop-spike"
