package com.aicode.feature.unpack

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TraceCapabilityProbeTest {

    @Test
    fun marksRootChannelsAvailableAndKeepsExternalTracesPending() {
        val report = UnpackDiagnosticReport(
            checks = listOf(
                DiagnosticCheck("ROOT_READY", "Root 可用", true, "uid=0"),
                DiagnosticCheck("PACKAGE_INSTALLED", "目标应用已安装", true, "PackageManager 可识别"),
                DiagnosticCheck("PROCESS_RUNNING", "目标进程运行中", true, "pid=1234"),
                DiagnosticCheck("MEMORY_READABLE", "目标进程内存可读", true, "可读取 /proc/1234/maps"),
                DiagnosticCheck("EBPF_ASSET", "eBPF 脱壳引擎可用", true, "内置资产存在")
            ),
            statusCode = "OK",
            summary = "预检通过"
        )

        val channels = TraceCapabilityProbe.probe(report)

        assertTrue(channels.first { it.id == "EBPF_METHOD_SAMPLE" }.available)
        assertTrue(channels.first { it.id == "MEMORY_SCAN_FALLBACK" }.available)
        listOf("LSPOSED_RESULT_FETCH", "NETWORK_TRACE", "BINDER_TRACE", "JNI_TRACE").forEach { id ->
            assertFalse(channels.first { it.id == id }.available)
        }
    }
}
