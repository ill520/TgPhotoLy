package com.local.tgphotosync

/**
 * 录音相关功能的总开关。
 *
 * 26.12.9 起，按产品要求冻结「实时守护录音」：关闭后，主页与实时设置里的
 * 录音来源一律视为未选择，实时录音服务不再介入。历史录音守护页不受影响。
 * 代码完整保留，日后只需把 REALTIME_ENABLED 改回 true 即可恢复。
 *
 * 做成 var 仅为便于离线仪器测试在进程内临时打开，以继续验证保留下来的底层
 * 实时录音代码；正式安装包里保持默认关闭，运行期不会改写。
 */
internal object RecordingFeature {
    @JvmField
    var REALTIME_ENABLED = false
}
