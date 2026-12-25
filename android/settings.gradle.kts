pluginManagement {
    repositories {
        google()
        mavenCentral()
        gradlePluginPortal()
    }
}
dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.PREFER_SETTINGS)
    repositories {
        google()
        mavenCentral()
    }
}
rootProject.name = "NikonMultiPull"
include(":core-ptpip")
include(":core-storage")
include(":core-data")
include(":core-discovery")
include(":core-transfer")
include(":feature-cameras")
include(":feature-settings")
include(":app")
