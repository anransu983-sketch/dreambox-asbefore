package com.suanran.dreambox.core.pack

/**
 * 功能包宿主信任表（审计 C-02/C-03/C-15 定版：桥权限以宿主白名单为准，
 * 不信包内 pack.json 自声明）。
 *
 * 规则：
 * - 只有本表登记的 packId 能被宿主打开；pack.json 里写的
 *   hostBackup/hostKernel/hostSect/hostRebirth/permissions/pluginHeaders
 *   一律不作为授权依据，只与本表取交集展示。
 * - [pluginMethods] 是该包网页 JS 可调用的 pluginId -> 方法白名单，
 *   含宿主桥（HostBackup 等）；不在表内的方法宿主直接拒绝分发。
 * - [dexSha256] 是宿主钉死的 plugins.dex SHA-256，**禁止手填**：
 *   由 packs/<id>/build-pack.sh 在 CI 里对实算 dex 生成 pack.json 的
 *   dexSha256，再由工作流脚本 packs/update-trust-hash.py 把同一哈希
 *   写回本文件并提交。为空表示该包尚未走过新流水线：宿主仍要求
 *   pack.json 内 dexSha256 存在且与实算一致（缺失/不符拒绝加载），
 *   但整包替换的防线要等 CI 回填钉死哈希后才完整（见审计报告）。
 *   包内容变更必须升 pack version 并同步本表 version 与注册表，
 *   同版本重打出的不同 dex 会被钉死哈希拒绝，属预期 fail-closed。
 * - [zipSha256] 同样由工作流实算回填，供安装侧（PackStore）校验
 *   下载 zip；为空时安装侧不得把空值当通过，见报告区域外事项。
 */
data class PackTrustEntry(
    val id: String,
    val version: String,
    val entryClass: String,
    /** 允许申请的运行时权限白名单（pack.json 声明与此取交集）。 */
    val permissions: Set<String> = emptySet(),
    /** pluginId -> 允许的方法名（含宿主桥插件）。 */
    val pluginMethods: Map<String, Set<String>> = emptyMap(),
    /** CI 实算回填，禁止手填；见类注释。 */
    val dexSha256: String = "",
    /** CI 实算回填，禁止手填；见类注释。 */
    val zipSha256: String = "",
) {
    fun allows(pluginId: String, method: String): Boolean =
        pluginMethods[pluginId]?.contains(method) == true

    fun allowsHostPlugin(pluginId: String): Boolean =
        pluginId.startsWith("Host") && pluginMethods.containsKey(pluginId)
}

object PackTrust {
    private val entries: Map<String, PackTrustEntry> = listOf(
        PackTrustEntry(
            id = "nodeforge",
            version = "31",
            entryClass = "com.suanran.pack.nodeforge.NodeForgePackEntry",
            pluginMethods = mapOf(
                "NodeForge" to setOf(
                    "deploy", "deployState", "saveTextFile", "importSubscription",
                    "importLocalConfig", "keyState", "genDeployKey", "importDeployKey",
                    "deleteDeployKey",
                ),
            ),
            dexSha256 = "7f4bdb2abc9da7a456fd041a1387717c2b1f1d2af351157d9957404ab956b849", // CI 实算回填，禁手填
            zipSha256 = "d3f0bdcca2bcbd55f2e8a766b621e3ff0e5071a6a59aa11242b8a9acaa5060ce", // CI 实算回填，禁手填
        ),
        PackTrustEntry(
            id = "iptest",
            version = "1",
            entryClass = "com.suanran.pack.iptest.IpTestPackEntry",
            // 纯链接包：无任何桥方法，外部检测站只许经系统浏览器打开。
            pluginMethods = emptyMap(),
            dexSha256 = "dc5a5877bf1cd3495ac6e347f9fae13753939c9aa29cde1864e89c02e8424405", // CI 实算回填，禁手填
            zipSha256 = "f81b19eeef37e1986e60f50d9f75553525e8bcf19e7fb0b5922979faf4d2aa08", // CI 实算回填，禁手填
        ),
        PackTrustEntry(
            id = "unlock",
            version = "1",
            entryClass = "com.suanran.pack.unlock.UnlockPackEntry",
            permissions = setOf("android.permission.INTERNET"),
            pluginMethods = mapOf("Unlock" to setOf("probe")),
            dexSha256 = "d10ce693b755215fe1616cb3f2e27d64963b7921ec856764d55ee92e0f04167d", // CI 实算回填，禁手填
            zipSha256 = "0533bb4e341b3f372da9595d467e55789d85b212722ed1e9a6f138090a5028d6", // CI 实算回填，禁手填
        ),
        PackTrustEntry(
            id = "webdav",
            version = "1",
            entryClass = "com.suanran.pack.webdav.WebDavPackEntry",
            permissions = setOf("android.permission.INTERNET"),
            pluginMethods = mapOf(
                "WebDav" to setOf(
                    "getConfig", "saveConfig", "test", "backupUpload",
                    "restorePrepare", "listBackups", "cleanupBackup",
                ),
                // 全量备份导出/恢复只有 webdav 包被宿主授予，其它包
                // 即使在 pack.json 里声明 hostBackup 也拿不到。
                "HostBackup" to setOf("export", "import"),
            ),
            dexSha256 = "c3fe193033a07971a9e1aa5149964849039bbe32dd570a85ab0bc7e7aae8bc8f", // CI 实算回填，禁手填
            zipSha256 = "56081a51645fc78c53777cdc78bb2452e1f18328b4cc15d39df58c7b20051490", // CI 实算回填，禁手填
        ),
        PackTrustEntry(
            id = "sshtty",
            version = "22",
            entryClass = "com.suanran.pack.sshtty.SshTermPackEntry",
            pluginMethods = mapOf(
                "SshTerm" to setOf(
                    "listServers", "saveServer", "genKeyPair", "getPublicKey",
                    "deleteServer", "exportBackup", "importBackup", "connect",
                    "termInput", "termResize", "disconnect", "tqStart", "tqState",
                    "ecsStart", "ecsState", "ipqStart", "ipqState", "nqStart",
                    "nqState", "cfStart", "cfState", "importSubscription",
                    "tuneStart", "tuneState", "tuneRollback",
                ),
            ),
            dexSha256 = "cec4afcce85ef4adc746583465e61d44920affeecf3655913cd53c649322ec15", // CI 实算回填，禁手填
            zipSha256 = "caf871cd8266d9140a4c3eadb635e1f987fad4e4674b0cdba24aea762ed98592", // CI 实算回填，禁手填
        ),
        // kernel / 门派(HostSect) / 轮回(HostRebirth) 包不在注册表、
        // 仓内无对应 pack，故不登记：宿主桥代码保留但无人能调用，
        // 任何包自声明 hostKernel/hostSect/hostRebirth 均无效（C-03/C-23）。
        // 将来真要上架，先在本表登记 id/version/entryClass/方法面，
        // 再进 PackStore 注册表。
    ).associateBy { it.id }

    fun entryOf(packId: String): PackTrustEntry? = entries[packId]

    /**
     * 需要宿主原生确认弹窗的敏感方法（审计 C-16：确认不能只靠页面 JS）。
     * 键为 "pluginId.method"；connect 仅在 acceptNewHostKey=true 时另行确认。
     */
    val sensitiveMethods: Set<String> = setOf(
        "HostBackup.export",
        "HostBackup.import",
        "SshTerm.exportBackup",
        "SshTerm.importBackup",
        "SshTerm.deleteServer",
        "SshTerm.importSubscription",
        "NodeForge.genDeployKey",
        "NodeForge.importDeployKey",
        "NodeForge.deleteDeployKey",
        "NodeForge.importSubscription",
        "NodeForge.importLocalConfig",
        "NodeForge.saveTextFile",
        "WebDav.restorePrepare",
        "WebDav.saveConfig",
    )
}
