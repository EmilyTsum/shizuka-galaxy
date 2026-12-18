// SPDX-License-Identifier: GPL-3.0-or-later
package dev.shizuka.galaxy.patch

/**
 * Semantic (method- and anchor-based) smali patcher for Samsung's Bluetooth.apk.
 *
 * Unlike line-number diffs in `bluetooth-apk.json`, each transform locates its
 * target `.method` by signature and inserts/replaces relative to stable Dalvik
 * instruction anchors (adapting local register names and branch labels). Used
 * automatically by [DexPatcher] whenever an OTA update or another Galaxy model's
 * `Bluetooth.apk` differs from the profiled class hashes.
 */
object SemanticDexPatcher {
    data class ClassPatch(val type: String, val name: String, val apply: (String) -> String)

    val ALL: List<ClassPatch> = listOf(
        ClassPatch("Lcom/android/bluetooth/Utils\$DualModeAudioSetting;", "DualModeAudioSetting", ::patchDualModeAudioSetting),
        ClassPatch("Lcom/android/bluetooth/btservice/AdapterService;", "AdapterService", ::patchAdapterService),
        ClassPatch("Lcom/android/bluetooth/btservice/ActiveDeviceManager;", "ActiveDeviceManager", ::patchActiveDeviceManager),
        ClassPatch("Lcom/android/bluetooth/a2dp/A2dpCodecConfig;", "A2dpCodecConfig", ::patchA2dpCodecConfig),
        ClassPatch("Lcom/android/bluetooth/a2dp/A2dpService;", "A2dpService", ::patchA2dpService),
        ClassPatch("Lcom/android/bluetooth/le_audio/LeAudioService;", "LeAudioService", ::patchLeAudioService),
        ClassPatch("Lcom/android/bluetooth/hfp/HeadsetStateMachine;", "HeadsetStateMachine", ::patchHeadsetStateMachine),
        ClassPatch("Lcom/android/bluetooth/btservice/AdapterServiceBinder;", "AdapterServiceBinder", ::patchAdapterServiceBinder),
    )

    fun patchClass(type: String, smali: String): String {
        val patch = ALL.firstOrNull { it.type == type }
            ?: throw PatchException("no semantic smali patch defined for $type")
        return patch.apply(smali)
    }

    /** Replaces the default `false` (0x0) for `persist.bluetooth.enable_dual_mode_audio` with `true` (0x1). */
    private fun patchDualModeAudioSetting(smali: String): String = editMethod(smali, "<clinit>()V") { body ->
        val re = Regex("""(const-string [vp]\d+, "persist\.bluetooth\.enable_dual_mode_audio"\s+)(const/4 ([vp]\d+), )0x0""")
        val m = re.find(body) ?: throw PatchException("DualModeAudioSetting: enable_dual_mode_audio anchor not found")
        body.replaceRange(m.range, "${m.groupValues[1]}${m.groupValues[2]}0x1")
    }

    /**
     * 1. Adds `s25CompletePreferredRequest` and calls it at the start of `sendPreferredAudioProfilesCallbackToApps`.
     * 2. Adds `s25RequiresClassicAudioProfile` and redirects `isProfileSupported` calls inside
     *    `isAllSupportedClassicAudioProfilesActive`.
     */
    private fun patchAdapterService(smali: String): String {
        var out = smali
        out = editMethod(out, "isAllSupportedClassicAudioProfilesActive(Landroid/bluetooth/BluetoothDevice;)Z") { body ->
            val callRe = Regex("""invoke-virtual \{p0, p1, ([vp]\d+)\}, Lcom/android/bluetooth/btservice/AdapterService;->isProfileSupported\(Landroid/bluetooth/BluetoothDevice;I\)Z""")
            val count = callRe.findAll(body).count()
            if (count == 0) throw PatchException("AdapterService: isProfileSupported call not found")
            callRe.replace(body) { m ->
                "invoke-direct {p0, p1, ${m.groupValues[1]}}, Lcom/android/bluetooth/btservice/AdapterService;->s25RequiresClassicAudioProfile(Landroid/bluetooth/BluetoothDevice;I)Z"
            }
        }
        out = editMethod(out, "sendPreferredAudioProfilesCallbackToApps(Landroid/bluetooth/BluetoothDevice;Landroid/os/Bundle;I)V") { body ->
            val localsRe = Regex("""(^\s*\.locals \d+\r?\n)""", RegexOption.MULTILINE)
            val m = localsRe.find(body) ?: throw PatchException("AdapterService: .locals not found in sendPreferredAudioProfilesCallbackToApps")
            body.replaceRange(
                m.range,
                "${m.groupValues[1]}\n    invoke-direct {p0, p2}, Lcom/android/bluetooth/btservice/AdapterService;->s25CompletePreferredRequest(Landroid/os/Bundle;)V\n",
            )
        }
        val helpers = """

.method private s25CompletePreferredRequest(Landroid/os/Bundle;)V
    .locals 5

    if-eqz p1, :s25_cpr_done

    iget-object v0, p0, Lcom/android/bluetooth/btservice/AdapterService;->mCsipGroupsPendingAudioProfileChanges:Ljava/util/Map;

    monitor-enter v0

    :try_start_0
    invoke-interface {v0}, Ljava/util/Map;->values()Ljava/util/Collection;

    move-result-object v1

    invoke-interface {v1}, Ljava/util/Collection;->iterator()Ljava/util/Iterator;

    move-result-object v1

    :s25_cpr_loop
    invoke-interface {v1}, Ljava/util/Iterator;->hasNext()Z

    move-result v2

    if-eqz v2, :s25_cpr_exit

    invoke-interface {v1}, Ljava/util/Iterator;->next()Ljava/lang/Object;

    move-result-object v2

    check-cast v2, Lcom/android/bluetooth/btservice/AdapterService${'$'}PendingAudioProfilePreferenceRequest;

    iget-object v3, v2, Lcom/android/bluetooth/btservice/AdapterService${'$'}PendingAudioProfilePreferenceRequest;->preferences:Landroid/os/Bundle;

    if-ne v3, p1, :s25_cpr_loop

    invoke-interface {v1}, Ljava/util/Iterator;->remove()V

    goto :s25_cpr_loop

    :s25_cpr_exit
    monitor-exit v0
    :try_end_0
    .catchall {:try_start_0 .. :try_end_0} :catchall_0

    goto :s25_cpr_done

    :catchall_0
    move-exception v4

    monitor-exit v0

    throw v4

    :s25_cpr_done
    return-void
.end method

.method private s25RequiresClassicAudioProfile(Landroid/bluetooth/BluetoothDevice;I)Z
    .locals 1

    invoke-virtual {p0, p1, p2}, Lcom/android/bluetooth/btservice/AdapterService;->isProfileSupported(Landroid/bluetooth/BluetoothDevice;I)Z

    move-result v0

    if-eqz v0, :s25_classic_required_done

    invoke-virtual {p0, p1, p2}, Lcom/android/bluetooth/btservice/AdapterService;->getProfileConnectionPolicy(Landroid/bluetooth/BluetoothDevice;I)I

    move-result v0

    if-eqz v0, :s25_classic_required_done

    const/4 v0, 0x1

    :s25_classic_required_done
    return v0
.end method
"""
        return out.trimEnd() + "\n" + helpers
    }

    /** Guards dual-mode checks in `handleA2dpActiveDeviceChanged` and `handleHfpActiveDeviceChanged` against null `p1`. */
    private fun patchActiveDeviceManager(smali: String): String {
        var out = smali
        for (sig in listOf(
            "handleA2dpActiveDeviceChanged(Landroid/bluetooth/BluetoothDevice;)V",
            "handleHfpActiveDeviceChanged(Landroid/bluetooth/BluetoothDevice;)V",
        )) {
            out = editMethod(out, sig) { body ->
                val re = Regex("""(invoke-static \{\}, Lcom/android/bluetooth/Utils;->isDualModeAudioEnabled\(\)Z\s+move-result ([vp]\d+)\s+if-eqz \2, (:[a-zA-Z0-9_]+))""")
                val m = re.find(body) ?: throw PatchException("ActiveDeviceManager: isDualModeAudioEnabled anchor not found in $sig")
                val skipLabel = m.groupValues[3]
                body.replaceRange(m.range, "if-eqz p1, $skipLabel\n\n    ${m.groupValues[1]}")
            }
        }
        return out
    }

    /** Lets aptX Adaptive (7) and aptX Lossless (12) bypass the identical-codec-type short-circuit in `setCodecConfigPreference`. */
    private fun patchA2dpCodecConfig(smali: String): String = editMethod(
        smali,
        "setCodecConfigPreference(Landroid/bluetooth/BluetoothDevice;Landroid/bluetooth/BluetoothCodecStatus;Landroid/bluetooth/BluetoothCodecConfig;)V",
    ) { body ->
        val anchorRe = Regex("""invoke-static \{p3, ([vp]\d+)\}, Lcom/android/bluetooth/a2dp/A2dpCodecConfig;->getPrioritizedCodecType\(Landroid/bluetooth/BluetoothCodecConfig;Ljava/util/List;\)I""")
        val anchor = anchorRe.find(body) ?: throw PatchException("A2dpCodecConfig: getPrioritizedCodecType anchor not found")
        val listReg = anchor.groupValues[1]
        // The first `if-ne` using the `move-result` register after getPrioritizedCodecType jumps to the apply path.
        val afterAnchor = body.substring(anchor.range.last + 1)
        val moveRe = Regex("""^\s*move-result ([vp]\d+)""", RegexOption.MULTILINE)
        val move = moveRe.find(afterAnchor) ?: throw PatchException("A2dpCodecConfig: move-result after getPrioritizedCodecType not found")
        val resReg = Regex.escape(move.groupValues[1])
        val branchRe = Regex("""if-ne (?:$resReg, [vp]\d+|[vp]\d+, $resReg), (:[a-zA-Z0-9_]+)""")
        val branch = branchRe.find(afterAnchor, move.range.last + 1) ?: throw PatchException("A2dpCodecConfig: apply-path label not found")
        val targetLabel = branch.groupValues[1]
        // Pick two local scratch registers that do not clobber the prioritized-codecs list register.
        val localsMatch = Regex("""^\s*\.locals (\d+)""", RegexOption.MULTILINE).find(body)
        val locals = localsMatch?.groupValues?.get(1)?.toIntOrNull() ?: 3
        val scratch = listOf("v1", "v2", "v0", "v3").filter { it != listReg && it.removePrefix("v").toInt() < locals }
        if (scratch.size < 2) throw PatchException("A2dpCodecConfig: insufficient scratch registers (locals=$locals, list=$listReg)")
        val r1 = scratch[0]
        val r2 = scratch[1]
        val insert = """invoke-virtual {p3}, Landroid/bluetooth/BluetoothCodecConfig;->getCodecType()I

    move-result $r1

    const/4 $r2, 0x7

    if-eq $r1, $r2, $targetLabel

    const/16 $r2, 0xc

    if-eq $r1, $r2, $targetLabel

    """
        body.replaceRange(anchor.range.first, anchor.range.first, insert)
    }

    /** Returns `false` from Samsung's `checkHqCodecState` when the active codec is aptX Adaptive (7) or Lossless (12). */
    private fun patchA2dpService(smali: String): String = editMethod(
        smali,
        "checkHqCodecState(Landroid/bluetooth/BluetoothDevice;)Z",
    ) { body ->
        val localsRe = Regex("""(^\s*\.locals (\d+)\r?\n)""", RegexOption.MULTILINE)
        val m = localsRe.find(body) ?: throw PatchException("A2dpService: .locals not found in checkHqCodecState")
        val locals = m.groupValues[2].toInt()
        val header = if (locals < 2) m.groupValues[1].replace(".locals $locals", ".locals 2") else m.groupValues[1]
        val insert = """
    invoke-virtual {p0, p1}, Lcom/android/bluetooth/a2dp/A2dpService;->getCodecStatus(Landroid/bluetooth/BluetoothDevice;)Landroid/bluetooth/BluetoothCodecStatus;

    move-result-object v0

    if-eqz v0, :s25_hq_stock

    invoke-virtual {v0}, Landroid/bluetooth/BluetoothCodecStatus;->getCodecConfig()Landroid/bluetooth/BluetoothCodecConfig;

    move-result-object v0

    if-eqz v0, :s25_hq_stock

    invoke-virtual {v0}, Landroid/bluetooth/BluetoothCodecConfig;->getCodecType()I

    move-result v0

    const/4 v1, 0x7

    if-eq v0, v1, :s25_hq_proxy

    const/16 v1, 0xc

    if-ne v0, v1, :s25_hq_stock

    :s25_hq_proxy
    const/4 v0, 0x0

    return v0

    :s25_hq_stock
"""
        body.replaceRange(m.range, header + insert)
    }

    /** Hands off active LE Audio device cleanly to A2DP when `setConnectionPolicy(dev, 0)` forbids LE Audio. */
    private fun patchLeAudioService(smali: String): String {
        val patched = editMethod(smali, "setConnectionPolicy(Landroid/bluetooth/BluetoothDevice;I)Z") { body ->
            val re = Regex("""(if-nez p2, :[a-zA-Z0-9_]+\s+(?:\.line \d+\s+)?)(invoke-virtual \{p0, p1, [vp]\d+\}, Lcom/android/bluetooth/le_audio/LeAudioService;->setEnabledState\(Landroid/bluetooth/BluetoothDevice;Z\)V)""")
            val m = re.find(body) ?: throw PatchException("LeAudioService: setEnabledState anchor not found in setConnectionPolicy")
            body.replaceRange(
                m.range,
                "${m.groupValues[1]}invoke-direct {p0, p1}, Lcom/android/bluetooth/le_audio/LeAudioService;->s25PrepareClassicHandoff(Landroid/bluetooth/BluetoothDevice;)V\n\n    ${m.groupValues[2]}",
            )
        }
        val helper = """

.method private s25PrepareClassicHandoff(Landroid/bluetooth/BluetoothDevice;)V
    .locals 3

    if-eqz p1, :s25_handoff_done

    iget-object v0, p0, Lcom/android/bluetooth/le_audio/LeAudioService;->mAudioManager:Landroid/media/AudioManager;

    invoke-virtual {v0}, Landroid/media/AudioManager;->getMode()I

    move-result v0

    if-nez v0, :s25_handoff_done

    iget-object v0, p0, Lcom/android/bluetooth/le_audio/LeAudioService;->mActiveAudioOutDevice:Landroid/bluetooth/BluetoothDevice;

    if-eqz v0, :s25_handoff_done

    invoke-virtual {p0, v0}, Lcom/android/bluetooth/le_audio/LeAudioService;->getGroupId(Landroid/bluetooth/BluetoothDevice;)I

    move-result v0

    invoke-virtual {p0, p1}, Lcom/android/bluetooth/le_audio/LeAudioService;->getGroupId(Landroid/bluetooth/BluetoothDevice;)I

    move-result v1

    if-ne v0, v1, :s25_handoff_done

    const/4 v1, -0x1

    if-eq v0, v1, :s25_handoff_done

    invoke-virtual {p0}, Lcom/android/bluetooth/profile/ProfileService;->getAdapterService()Lcom/android/bluetooth/btservice/AdapterService;

    move-result-object v0

    invoke-virtual {v0}, Lcom/android/bluetooth/btservice/AdapterService;->getA2dpService()Ljava/util/Optional;

    move-result-object v0

    invoke-virtual {v0}, Ljava/util/Optional;->isEmpty()Z

    move-result v1

    if-nez v1, :s25_handoff_done

    invoke-virtual {v0}, Ljava/util/Optional;->get()Ljava/lang/Object;

    move-result-object v0

    check-cast v0, Lcom/android/bluetooth/a2dp/A2dpService;

    invoke-virtual {v0, p1}, Lcom/android/bluetooth/a2dp/A2dpService;->getConnectionPolicy(Landroid/bluetooth/BluetoothDevice;)I

    move-result v1

    const/16 v2, 0x64

    if-ne v1, v2, :s25_handoff_done

    invoke-virtual {v0, p1}, Lcom/android/bluetooth/a2dp/A2dpService;->getConnectionState(Landroid/bluetooth/BluetoothDevice;)I

    move-result v1

    const/4 v2, 0x2

    if-ne v1, v2, :s25_handoff_done

    invoke-virtual {v0, p1}, Lcom/android/bluetooth/a2dp/A2dpService;->setActiveDevice(Landroid/bluetooth/BluetoothDevice;)Z

    move-result v1

    if-eqz v1, :s25_handoff_done

    invoke-virtual {v0}, Lcom/android/bluetooth/a2dp/A2dpService;->getActiveDevice()Landroid/bluetooth/BluetoothDevice;

    move-result-object v0

    invoke-static {v0, p1}, Ljava/util/Objects;->equals(Ljava/lang/Object;Ljava/lang/Object;)Z

    move-result v0

    if-eqz v0, :s25_handoff_done

    const/4 v0, 0x1

    invoke-virtual {p0, v0}, Lcom/android/bluetooth/le_audio/LeAudioService;->removeActiveDevice(Z)Z

    :s25_handoff_done
    return-void
.end method
"""
        return patched.trimEnd() + "\n" + helper
    }

    /** Wires aptX Voice (SWB) reporting in `HeadsetStateMachine` when the stock class has `mHasSwbAptXEnabled`. */
    private fun patchHeadsetStateMachine(smali: String): String {
        if (!smali.contains("mHasSwbAptXEnabled:Z")) return smali
        var out = smali
        out = editMethod(out, "getCodecName()Ljava/lang/String;") { body ->
            val re = Regex("""iget-boolean ([vp]\d+), p0, Lcom/android/bluetooth/hfp/HeadsetStateMachine;->mHasRvpEnabled:Z""")
            val m = re.find(body) ?: throw PatchException("HeadsetStateMachine: mHasRvpEnabled not found in getCodecName")
            val r = m.groupValues[1]
            val insert = """iget-boolean $r, p0, Lcom/android/bluetooth/hfp/HeadsetStateMachine;->mHasSwbAptXEnabled:Z

    if-eqz $r, :s25_aptx_codec_done

    const-string p0, "not_supported"

    return-object p0

    :s25_aptx_codec_done
    """
            body.replaceRange(m.range.first, m.range.first, insert)
        }
        out = editMethod(out, "getSamplerate()Ljava/lang/String;") { body ->
            val re = Regex("""iget-boolean ([vp]\d+), p0, Lcom/android/bluetooth/hfp/HeadsetStateMachine;->mHasRvpEnabled:Z""")
            val m = re.find(body) ?: throw PatchException("HeadsetStateMachine: mHasRvpEnabled not found in getSamplerate")
            val r = m.groupValues[1]
            val insert = """iget-boolean $r, p0, Lcom/android/bluetooth/hfp/HeadsetStateMachine;->mHasSwbAptXEnabled:Z

    if-eqz $r, :s25_aptx_rate_done

    const-string p0, "32000"

    return-object p0

    :s25_aptx_rate_done
    """
            body.replaceRange(m.range.first, m.range.first, insert)
        }
        out = editMethod(out, "setAudioParameters()V") { body ->
            var b = body
            val re1 = Regex("""(invoke-virtual \{([vp]\d+), ([vp]\d+)\}, Landroid/media/AudioManager;->setParameters\(Ljava/lang/String;\)V\s+)((?:\.line \d+\s+)?invoke-virtual \{p0\}, Lcom/android/bluetooth/hfp/HeadsetStateMachine;->getCurrentDeviceName\(\)Ljava/lang/String;)""")
            val m1 = re1.find(b) ?: throw PatchException("HeadsetStateMachine: setParameters/getCurrentDeviceName anchor not found")
            val amReg = m1.groupValues[2]
            val tmpReg = m1.groupValues[3]
            val ins1 = """
    iget-object $tmpReg, p0, Lcom/android/bluetooth/hfp/HeadsetStateMachine;->mHeadsetService:Lcom/android/bluetooth/hfp/HeadsetService;

    invoke-virtual {$tmpReg}, Lcom/android/bluetooth/hfp/HeadsetService;->isAptXSwbEnabled()Z

    move-result $tmpReg

    if-eqz $tmpReg, :s25_aptx_swb_managed_done

    iget-boolean $tmpReg, p0, Lcom/android/bluetooth/hfp/HeadsetStateMachine;->mHasSwbAptXEnabled:Z

    if-eqz $tmpReg, :s25_aptx_swb_managed_off

    const-string $tmpReg, "bt_swb=0"

    goto :s25_aptx_swb_managed_send

    :s25_aptx_swb_managed_off
    const-string $tmpReg, "bt_swb=65535"

    :s25_aptx_swb_managed_send
    invoke-virtual {$amReg, $tmpReg}, Landroid/media/AudioManager;->setParameters(Ljava/lang/String;)V

    :s25_aptx_swb_managed_done

    """
            b = b.replaceRange(m1.range, m1.groupValues[1] + ins1 + m1.groupValues[4])

            val re2 = Regex("""(const-string ([vp]\d+), ";g_sco_samplerate="\s+invoke-virtual \{([vp]\d+), \2\}, Ljava/lang/StringBuilder;->append\(Ljava/lang/String;\)Ljava/lang/StringBuilder;)""")
            val m2 = re2.find(b) ?: throw PatchException("HeadsetStateMachine: ;g_sco_samplerate= anchor not found")
            val strReg = m2.groupValues[2]
            val sbReg = m2.groupValues[3]
            val ins2 = """iget-object $strReg, p0, Lcom/android/bluetooth/hfp/HeadsetStateMachine;->mHeadsetService:Lcom/android/bluetooth/hfp/HeadsetService;

    invoke-virtual {$strReg}, Lcom/android/bluetooth/hfp/HeadsetService;->isAptXSwbEnabled()Z

    move-result $strReg

    if-eqz $strReg, :s25_aptx_swb_done

    iget-boolean $strReg, p0, Lcom/android/bluetooth/hfp/HeadsetStateMachine;->mHasSwbAptXEnabled:Z

    if-eqz $strReg, :s25_aptx_swb_off

    const-string $strReg, ";bt_swb=0"

    goto :s25_aptx_swb_append

    :s25_aptx_swb_off
    const-string $strReg, ";bt_swb=65535"

    :s25_aptx_swb_append
    invoke-virtual {$sbReg, $strReg}, Ljava/lang/StringBuilder;->append(Ljava/lang/String;)Ljava/lang/StringBuilder;

    :s25_aptx_swb_done
    """
            b.replaceRange(m2.range.first, m2.range.first, ins2)
        }
        return out
    }

    /**
     * Blocks Google Play Services (`com.google.android.gms` / Fast Pair) from overwriting a
     * device's user-chosen alias via `setRemoteAlias`, returning `BluetoothStatusCodes.SUCCESS`
     * (0) early while allowing Settings and other callers through normally.
     */
    private fun patchAdapterServiceBinder(smali: String): String = editMethod(
        smali,
        "setRemoteAlias(Landroid/bluetooth/BluetoothDevice;Ljava/lang/String;Landroid/content/AttributionSource;)I",
    ) { body ->
        val localsRe = Regex("""(^\s*\.locals (\d+)\r?\n)""", RegexOption.MULTILINE)
        val m = localsRe.find(body) ?: throw PatchException("AdapterServiceBinder: .locals not found in setRemoteAlias")
        val locals = m.groupValues[2].toInt()
        val header = if (locals < 2) m.groupValues[1].replace(".locals $locals", ".locals 2") else m.groupValues[1]
        val invokeGetPkg = if (locals >= 13) {
            "invoke-virtual/range {p3 .. p3}, Landroid/content/AttributionSource;->getPackageName()Ljava/lang/String;"
        } else {
            "invoke-virtual {p3}, Landroid/content/AttributionSource;->getPackageName()Ljava/lang/String;"
        }
        val insert = """
    if-eqz p3, :s25_alias_allow

    const-string v0, "com.google.android.gms"

    $invokeGetPkg

    move-result-object v1

    invoke-virtual {v0, v1}, Ljava/lang/String;->equals(Ljava/lang/Object;)Z

    move-result v0

    if-eqz v0, :s25_alias_allow

    const/4 v0, 0x0

    return v0

    :s25_alias_allow
"""
        body.replaceRange(m.range, header + insert)
    }

    /** Finds `.method ... <signature>` .. `.end method` and applies [transform] to that method block. */
    private fun editMethod(smali: String, signature: String, transform: (String) -> String): String {
        val headerRe = Regex("""^\.method [^\r\n]*\s${Regex.escape(signature)}\r?$""", RegexOption.MULTILINE)
        val m = headerRe.find(smali) ?: throw PatchException("method $signature not found")
        val start = m.range.first
        val endMarker = "\n.end method"
        val endIdx = smali.indexOf(endMarker, start)
        if (endIdx < 0) throw PatchException("unclosed method $signature")
        val end = endIdx + endMarker.length
        val body = smali.substring(start, end)
        return smali.substring(0, start) + transform(body) + smali.substring(end)
    }
}
