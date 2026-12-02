pluginManagement {
    repositories {
        google()
        // Mirror Maven Central của Google: khi repo.maven.apache.org bị
        // giới hạn lượt tải (429) hoặc lỗi tạm thời, Gradle vẫn tải được
        // cùng artifact từ đây. Đã kiểm chứng 3 artifact lỗi trong CI
        // (kotlin-stdlib/reflect 1.9.22, annotations 13.0) đều có trên mirror.
        maven { url = uri("https://maven-central.storage-download.googleapis.com/maven2") }
        mavenCentral()
        gradlePluginPortal()
    }
}
dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        google()
        maven { url = uri("https://maven-central.storage-download.googleapis.com/maven2") }
        mavenCentral()
    }
}
rootProject.name = "redmi-watch-5-active-companion"
include(":app")
