pluginManagement {
    repositories {
        google()
        mavenCentral()
        gradlePluginPortal()
    }
}
dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        google()
        mavenCentral()
        // The classic Xposed API artifacts. compileOnly: the interfaces are
        // supplied by LSPosed inside each hooked process, never bundled here.
        maven("https://api.xposed.info/")
    }
}
rootProject.name = "VCamPro"
include(":app")
include(":hook")
