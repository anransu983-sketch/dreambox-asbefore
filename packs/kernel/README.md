# kernel 包（未上架）

审计 C-23 定版：本包不在 PackStore 注册表、也不在宿主信任表
（core/src/core/pack/PackTrust.kt）登记，CI 工作流
build-kernel-pack.yml 已删除，不再构建/上传到 packs Release。

宿主侧 HostKernel 桥代码保留，但没有任何包被授予该权限，
pack.json 自声明 `"hostKernel": true` 不产生任何授权。

将来真要上架：先在 PackTrust 登记 id/version/entryClass/方法面，
再进 PackStore 注册表，最后恢复构建工作流并走哈希回填流水线。
