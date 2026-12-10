package com.suanran.dreambox.runtime.service.session

import com.suanran.dreambox.core.model.OverrideSpec
import java.io.File

/**
 * 本地控制器覆写（1.253）：编译运行配置时，若配置本身没写
 * external-controller，就补一个 127.0.0.1:9090（仅本机回环），让工具箱
 * 的规则命中诊断与连接查看能读到本地控制器；配置自带控制器时不动。
 *
 * 动机：1.252 真机反馈规则命中一直报未核——用户订阅配置里没开控制器，
 * 诊断页只能读 9090。补在编译层而不是改用户订阅：用户配置原样不动，
 * 下次订阅更新也不会被冲掉；关代理即失效，不留常驻端口。
 */
object ExternalControllerOverride {
    const val FILE_NAME = "__external_controller__.js"
    const val CONTROLLER = "127.0.0.1:9090"

    fun materialize(profileDir: File): OverrideSpec {
        profileDir.mkdirs()
        val file = File(profileDir, FILE_NAME)
        file.writeText(buildScript())
        return OverrideSpec(path = file.absolutePath, ext = "js")
    }

    fun buildScript(): String =
        """
        |function main(profile) {
        |  if (profile["external-controller"]) return profile;
        |  profile["external-controller"] = "127.0.0.1:9090";
        |  return profile;
        |}
        """.trimMargin()
}
