rootProject.name = "KursovikKMP"
enableFeaturePreview("TYPESAFE_PROJECT_ACCESSORS")

pluginManagement {
    repositories {
        google {
            mavenContent {
                includeGroupAndSubgroups("androidx")
                includeGroupAndSubgroups("com.android")
                includeGroupAndSubgroups("com.google")
            }
        }
        mavenCentral()
        gradlePluginPortal()
    }
}

dependencyResolutionManagement {
    repositories {
        google {
            mavenContent {
                includeGroupAndSubgroups("androidx")
                includeGroupAndSubgroups("com.android")
                includeGroupAndSubgroups("com.google")
            }
        }
        mavenCentral()
    }
}

include(":composeApp")
include(":backend")

include(":core:common")
include(":core:database")
include(":core:mvvm")
include(":core:navigation")
include(":core:network")
include(":core:remoteresult")
include(":core:uikit")
include(":core:settings")
include(":core:memorycache")
include(":core:domain")
include(":core:validation")

include(":feature:main")
include(":feature:home:home-data")
include(":feature:home:home-domain")
include(":feature:profile:data")
include(":feature:profile:domain")
include(":feature:auth:auth-data")
include(":feature:auth:auth-domain")
include(":feature:auth:auth-ui")
