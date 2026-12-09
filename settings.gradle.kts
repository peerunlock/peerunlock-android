pluginManagement {
    repositories {
        google()
        mavenCentral()
    }
}
dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        exclusiveContent {
            forRepository {
                ivy {
                    name = "peerUnlockReleases"
                    url = uri("https://github.com/peerunlock/peerunlock/releases/download")
                    patternLayout {
                        artifact("v[revision]/[artifact]-v[revision]-android.[ext]")
                    }
                    metadataSources { artifact() }
                }
            }
            filter { includeModule("org.peerunlock", "peerunlock-mobile") }
        }
        google()
        mavenCentral()
    }
}
rootProject.name = "peerunlock-android"
