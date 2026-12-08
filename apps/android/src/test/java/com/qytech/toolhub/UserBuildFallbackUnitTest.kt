package com.qytech.toolhub

import com.qytech.toolhub.data.CrashDiagnosticsRepository
import com.qytech.toolhub.data.HardwareRepository
import com.qytech.toolhub.data.OtgMode
import com.qytech.toolhub.data.OtgRepository
import com.qytech.toolhub.data.TelemetryRepository
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.FileFilter
import java.io.FilenameFilter

class UserBuildFallbackUnitTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    /**
     * 模拟 SELinux 禁止 dir { read }（listFiles 返回 null）但允许 dir { search }（子文件可直达）的目录。
     */
    private class UnlistableDir(delegate: File) : File(delegate.path) {
        override fun list(): Array<String>? = null
        override fun list(filter: FilenameFilter?): Array<String>? = null
        override fun listFiles(): Array<File>? = null
        override fun listFiles(filter: FileFilter?): Array<File>? = null
        override fun listFiles(filter: FilenameFilter?): Array<File>? = null
    }

    @Test
    fun otgDiscovery_findsMx5NodeNormallyAndWhenDirectoryListingIsBlocked() {
        val sysRoot = tempFolder.newFolder("sys_otg")
        val phyDir = File(sysRoot, "devices/platform/fe8a0000.usb2-phy").apply { mkdirs() }
        val otgFile = File(phyDir, "otg_mode").apply { writeText("otg\n") }

        val normalNodes = OtgRepository.discoverOtgNodes(sysRoot)
        assertEquals(1, normalNodes.size)
        assertEquals(otgFile.canonicalPath, normalNodes[0].path)
        assertEquals(OtgMode.OTG, normalNodes[0].currentMode)

        // 去掉 devices 与 devices/platform 的读权限（仅保留执行/search 权限），模拟 listFiles() 返回 null
        val devicesDir = File(sysRoot, "devices")
        val platformDir = File(devicesDir, "platform")
        try {
            platformDir.setReadable(false, false)
            devicesDir.setReadable(false, false)
            assertNull(platformDir.listFiles())
            assertTrue(otgFile.exists())

            val fallbackNodes = OtgRepository.discoverOtgNodes(sysRoot)
            assertEquals(1, fallbackNodes.size)
            assertEquals(otgFile.canonicalPath, fallbackNodes[0].path)
            assertEquals(OtgMode.OTG, fallbackNodes[0].currentMode)
        } finally {
            devicesDir.setReadable(true, false)
            platformDir.setReadable(true, false)
        }
    }

    @Test
    fun thermalDiscovery_sortsZonesAndFallsBackWhenListFilesReturnsNull() {
        val thermalRoot = tempFolder.newFolder("thermal_fallback")
        val z10 = File(thermalRoot, "thermal_zone10").apply { mkdirs() }
        File(z10, "type").writeText("npu-thermal\n")
        File(z10, "temp").writeText("45100\n")

        val z0 = File(thermalRoot, "thermal_zone0").apply { mkdirs() }
        File(z0, "type").writeText("soc-thermal\n")
        File(z0, "temp").writeText("51200\n")

        val z2 = File(thermalRoot, "thermal_zone2").apply { mkdirs() }
        File(z2, "type").writeText("gpu-thermal\n")
        File(z2, "temp").writeText("48900\n")

        val normalDirs = HardwareRepository.discoverThermalZoneDirs(thermalRoot)
        assertEquals(
            listOf("thermal_zone0", "thermal_zone2", "thermal_zone10"),
            normalDirs.map { it.name },
        )

        val unlistable = UnlistableDir(thermalRoot)
        val fallbackDirs = HardwareRepository.discoverThermalZoneDirs(unlistable)
        assertEquals(
            listOf("thermal_zone0", "thermal_zone2", "thermal_zone10"),
            fallbackDirs.map { it.name },
        )

        val zones = HardwareRepository.readThermalZones(unlistable)
        assertEquals(3, zones.size)
        assertEquals("soc-thermal", zones[0].type)
        assertEquals("51.2 °C", zones[0].formattedTemp)
        assertEquals("gpu-thermal", zones[1].type)
        assertEquals("npu-thermal", zones[2].type)
    }

    @Test
    fun gpuDevfreqDiscovery_readsMx5NodeNormallyAndWhenListFilesReturnsNull() {
        val devfreqRoot = tempFolder.newFolder("devfreq_fallback")
        val gpuDir = File(devfreqRoot, "fde60000.gpu").apply { mkdirs() }
        File(gpuDir, "cur_freq").writeText("600000000\n")
        File(gpuDir, "max_freq").writeText("800000000\n")
        File(gpuDir, "load").writeText("37@600000000Hz\n")
        File(gpuDir, "governor").writeText("simple_ondemand\n")

        val normalDirs = HardwareRepository.discoverGpuDevfreqDirs(devfreqRoot)
        assertEquals(listOf("fde60000.gpu"), normalDirs.map { it.name })

        val unlistable = UnlistableDir(devfreqRoot)
        val fallbackDirs = HardwareRepository.discoverGpuDevfreqDirs(unlistable)
        assertEquals(listOf("fde60000.gpu"), fallbackDirs.map { it.name })

        val gpuSample = TelemetryRepository.readGpuSample(unlistable)
        assertTrue(gpuSample.available)
        assertEquals("fde60000.gpu", gpuSample.nodeName)
        assertEquals(600L, gpuSample.curFreqMHz)
        assertEquals(800L, gpuSample.maxFreqMHz)
        assertEquals(37f, gpuSample.usagePercent, 0.01f)
        assertEquals("simple_ondemand", gpuSample.governor)
    }

    @Test
    fun crashDiagnostics_parsesDumpsysDropboxAndLogcatCrash() {
        val dropboxRaw = """
            Drop box contents: 138 entries
            Searching for: system_app_crash

            ========================================
            2026-11-27 10:29:59 system_app_crash (text, 2457 bytes)
            Process: cn.devtech.dmp
            PID: 1305
            Package: cn.devtech.dmp v115 (0.0.115)

            java.lang.RuntimeException: Unable to instantiate application
            	at android.app.LoadedApk.makeApplication(LoadedApk.java:1364)
        """.trimIndent()

        val anrs = CrashDiagnosticsRepository.parseDumpsysDropboxOutput(dropboxRaw)
        assertEquals(1, anrs.size)
        assertEquals("system_app_crash", anrs[0].tag)
        assertEquals("cn.devtech.dmp", anrs[0].processName)
        assertTrue(anrs[0].reason.contains("RuntimeException"))

        val logcatRaw = """
            --------- beginning of crash
            11-27 10:30:10.180   998  1042 E AndroidRuntime: FATAL EXCEPTION: Back-P10-1
            11-27 10:30:10.180   998  1042 E AndroidRuntime: Process: com.google.android.inputmethod.latin, PID: 998
            11-27 10:30:10.180   998  1042 E AndroidRuntime: java.lang.IllegalStateException: Bad cert
            11-27 10:30:10.180   998  1042 E AndroidRuntime: 	at mi.run(PG:564)
            11-27 12:48:55.037  3328  3368 F libc    : Fatal signal 6 (SIGABRT), code -1 (SI_QUEUE) in tid 3368 (bt_hci_thread), pid 3328 (droid.bluetooth)
        """.trimIndent()

        val crashes = CrashDiagnosticsRepository.parseLogcatCrashOutput(logcatRaw)
        assertEquals(2, crashes.size)
        // 倒序返回，最新在前
        assertEquals("droid.bluetooth", crashes[0].processName)
        assertEquals("3328", crashes[0].pid)
        assertEquals("3368", crashes[0].tid)
        assertTrue(crashes[0].signalText.contains("SIGABRT"))

        assertEquals("com.google.android.inputmethod.latin", crashes[1].processName)
        assertEquals("998", crashes[1].pid)
        assertTrue(crashes[1].signalText.contains("IllegalStateException"))
        assertEquals("at mi.run(PG:564)", crashes[1].topStackFrame)
    }

    @Test
    fun telemetry_parsesDumpsysCpuInfoLoad() {
        val raw = """
            Load: 0.43 / 0.28 / 0.23
            CPU usage from 502907ms to 202863ms ago:
              7.5% 1095/cn.devtech.dmp: 5.5% user + 1.9% kernel
        """.trimIndent()

        assertEquals("0.43 / 0.28 / 0.23", TelemetryRepository.parseDumpsysCpuInfoLoad(raw))
        assertNull(TelemetryRepository.parseDumpsysCpuInfoLoad("no load header"))
    }

    @Test
    fun audio_parsesAudioFlingerOutputThreads() {
        val raw = """
            Hardware status: 0
            Output thread 0xb4000070cf989a60, name AudioOut_D, tid 417, type 0 (MIXER):
              I/O handle: 13
              Standby: no
              Sample rate: 48000 Hz
              HAL frame count: 480
              HAL format: 0x1 (AUDIO_FORMAT_PCM_16_BIT)
              HAL buffer size: 1920 bytes
              Channel count: 2
              Output devices: 0x2 (AUDIO_DEVICE_OUT_SPEAKER)
            Output thread 0xb4000070cec72a60, name AudioOut_35, tid 1734, type 0 (MIXER):
              Standby: yes
              Sample rate: 96000 Hz
              HAL frame count: 15360
              HAL format: 0x3 (AUDIO_FORMAT_PCM_32_BIT)
              HAL buffer size: 122880 bytes
              Channel count: 2
              Output devices:  (Empty device types)
        """.trimIndent()

        val cards = HardwareRepository.parseAudioFlingerOutputThreads(raw)
        assertEquals(1, cards.size)
        assertEquals("AudioFlinger", cards[0].id)
        assertEquals(2, cards[0].streams.size)

        val active = cards[0].streams[0]
        assertTrue(active.isActive)
        assertEquals("RUNNING", active.statusText)
        assertEquals("AudioOut_D (SPEAKER)", active.streamName)
        assertEquals("48000 Hz", active.rate)
        assertEquals("PCM_16_BIT", active.format)
        assertEquals("2", active.channels)

        val standby = cards[0].streams[1]
        assertEquals(false, standby.isActive)
        assertEquals("STANDBY", standby.statusText)
        assertEquals("AudioOut_35", standby.streamName)
        assertEquals("96000 Hz", standby.rate)
        assertEquals("PCM_32_BIT", standby.format)
    }

    @Test
    fun cpuFreqBounds_succeedsWhenOnlyMaxFreqIsWritable() {
        val cpufreqRoot = tempFolder.newFolder("cpufreq_partial")
        val p0 = File(cpufreqRoot, "policy0").apply { mkdirs() }
        val gov = File(p0, "scaling_governor").apply { writeText("interactive\n") }
        val minF = File(p0, "scaling_min_freq").apply { writeText("408000\n") }
        val maxF = File(p0, "scaling_max_freq").apply { writeText("1992000\n") }
        File(p0, "scaling_cur_freq").writeText("1608000\n")
        File(p0, "related_cpus").writeText("0 1 2 3\n")

        try {
            gov.setReadOnly()
            minF.setReadOnly()

            val policies = HardwareRepository.readCpuPolicies(cpufreqRoot)
            assertEquals(1, policies.size)
            assertTrue(policies[0].isWritable)

            val updated = HardwareRepository.setCpuFreqBounds(
                policyName = "policy0",
                minKHz = 408000L,
                maxKHz = 1416000L,
                cpufreqRoot = cpufreqRoot,
            ).getOrThrow()
            assertEquals(1416000L, updated.maxKHz)
            assertEquals("1416000", maxF.readText().trim())
        } finally {
            gov.setWritable(true, false)
            minF.setWritable(true, false)
        }
    }
}
