plugins {
    id("com.android.library")
}

android {
    namespace = "dev.flycat.loader"
    defaultConfig {
        // C-30：声明后 consumer-rules.pro 才会被消费方 R8 引用，
        // 否则 loader 类的 keep 只靠 app/proguard 里的重复规则兜底。
        consumerProguardFiles("consumer-rules.pro")
    }
    sourceSets {
        getByName("main") {
            java.directories.apply {
                clear()
                add("src")
            }
        }
    }
}

dependencies {
    implementation(libs.hiddenapibypass)
}
