/*
 * This file is part of FlyCat.
 *
 * FlyCat is free software: you can redistribute it and/or modify
 * it under the terms of the GNU Affero General Public License as
 * published by the Free Software Foundation, either version 3 of the
 * License.
 *
 * This program is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE. See the
 * GNU Affero General Public License for more details.
 *
 * You should have received a copy of the GNU Affero General Public License
 * along with this program. If not, see <https://www.gnu.org/licenses/>.
 *
 * Copyright (c)  YumeYucca 2025 - Present
 * Based on YumeBox by YumeYucca
 *
 */

@file:Suppress("UnstableApiUsage")


rootProject.name = "DreamBox"

enableFeaturePreview("TYPESAFE_PROJECT_ACCESSORS")
enableFeaturePreview("STABLE_CONFIGURATION_CACHE")

pluginManagement {
    repositories {
        // fytxt 插件 vendor 进仓（oom-wg.dev 源站不可达、sawahara 镜像 runner 解析不到）
        maven { url = uri("gradle/vendor-maven") }
        mavenLocal()
        mavenCentral()
        google()
        gradlePluginPortal()
        // jetbrains.space DNS 不可达时动态版本 listing 会被毒化，限定只查 org.jetbrains
        maven("https://maven.pkg.jetbrains.space/kotlin/p/kotlin/bootstrap") {
            content { includeGroupAndSubgroups("org.jetbrains") }
        }
        maven("https://maven.pkg.jetbrains.space/kotlin/p/kotlin/dev") {
            content { includeGroupAndSubgroups("org.jetbrains") }
        }
        maven("https://jitpack.io")
        maven("https://maven.aliyun.com/nexus/content/repositories/releases/") {
            content {
                excludeGroupAndSubgroups("ren.shiror")
                excludeGroupAndSubgroups("work.niggergo")
                excludeGroupAndSubgroups("dev.oom-wg")
            }
        }
        maven("https://oom-maven.sawahara.host") {
            content {
                includeGroupAndSubgroups("ren.shiror")
                includeGroupAndSubgroups("work.niggergo")
                includeGroupAndSubgroups("dev.oom-wg")
            }
        }
        // maven("https://maven.oom-wg.dev") // 源站不可达会毒化整个解析，改走上方 sawahara 镜像
    }
}

// 设置插件的类路径（gropify引入Jackson 3）在根项目的构建脚本块外部解析，因此此处单独强制执行易受攻击版本的最低版本要求。
// 请保持与gradle/libs.versions.toml（jackson3、netty、guava）中的版本同步。
buildscript {
    configurations["classpath"].resolutionStrategy.eachDependency {
        when {
            requested.group.startsWith("tools.jackson") -> useVersion("3.1.6")
            requested.group == "io.netty" -> useVersion("4.2.17.Final")
            requested.group == "com.google.guava" -> useVersion("32.0.0-android")
        }
    }
}

dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)

    repositories {
        // fytxt exportDeps 的 ren.shiror 运行时依赖同样走 vendor
        maven { url = uri("gradle/vendor-maven") }
        mavenLocal()
        mavenCentral()
        google()
        gradlePluginPortal()
        maven("https://jitpack.io")
        maven("https://raw.githubusercontent.com/MetaCubeX/maven-backup/main/releases")
        maven("https://maven.aliyun.com/nexus/content/repositories/releases/") {
            content {
                excludeGroupAndSubgroups("ren.shiror")
                excludeGroupAndSubgroups("work.niggergo")
                excludeGroupAndSubgroups("dev.oom-wg")
            }
        }
        maven("https://oom-maven.sawahara.host") {
            content {
                includeGroupAndSubgroups("ren.shiror")
                includeGroupAndSubgroups("work.niggergo")
                includeGroupAndSubgroups("dev.oom-wg")
            }
        }
        // maven("https://maven.oom-wg.dev") // 源站不可达会毒化整个解析，改走上方 sawahara 镜像
        maven("https://maven.kr328.app/releases")
    }
}

plugins {
}

include(
    ":core",
    ":locale",
    ":ui",
    ":data",
    ":extension",
    ":app",
    ":feature:about",
    ":feature:dashboard",
    ":feature:editor",
    ":feature:home",
    ":feature:log",
    ":feature:override",
    ":feature:profiles",
    ":feature:proxy",
    ":feature:settings",
    ":runtime:api",
    ":runtime:client",
    ":runtime:service",
    ":pack",
)
