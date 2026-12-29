package app.template.patches.gboard.voice

import app.morphe.patcher.extensions.InstructionExtensions.addInstructions
import app.morphe.patcher.extensions.InstructionExtensions.addInstructionsWithLabels
import app.morphe.patcher.extensions.InstructionExtensions.getInstruction
import app.morphe.patcher.extensions.InstructionExtensions.replaceInstruction
import app.morphe.patcher.patch.PatchException
import app.morphe.patcher.patch.classDefByOrNull
import app.morphe.patcher.patch.classDefForEach
import app.morphe.patcher.patch.mutableClassDefBy
import app.morphe.patcher.patch.patch
import app.morphe.patcher.patch.resourceFile
import app.morphe.patcher.patch.resourceXml
import app.morphe.patcher.util.proxy.mutableTypes.MutableMethod
import com.android.tools.smali.dexlib2.AccessFlags
import com.android.tools.smali.dexlib2.Opcode
import com.android.tools.smali.dexlib2.builder.MutableMethodImplementation
import com.android.tools.smali.dexlib2.immutable.ImmutableMethod
import com.android.tools.smali.dexlib2.immutable.ImmutableMethodParameter
import com.android.tools.smali.dexlib2.iface.instruction.FiveRegisterInstruction
import com.android.tools.smali.dexlib2.iface.instruction.ReferenceInstruction
import com.android.tools.smali.dexlib2.iface.reference.MethodReference
import com.android.tools.smali.dexlib2.iface.reference.StringReference

private const val NO_NET_EXT = "Lapp/template/extension/gboard/OnlineFeatures;"
private const val NET_GUARD = "Lapp/template/extension/gboard/NetGuard;"
private const val NO_NETWORK = "Lapp/template/extension/gboard/NoNetwork;"

private val NETWORK_PERMISSIONS = listOf(
    "android.permission.INTERNET",
    "android.permission.ACCESS_NETWORK_STATE",
    "android.permission.ACCESS_WIFI_STATE",
)

// Gboard modules that only work online. Found by the name each module logs with.
private val ONLINE_MODULES = listOf(
    "GifAccessPointProviderModule",        // GIF button
    "GifExtensionImpl",                    // GIF keyboard
    "StickerAccessPointProviderModule",    // Sticker button
    "StickerExtension",                    // Sticker keyboard
    "CustomStickerKeyboardProviderModule", // Custom stickers
    "TranslateAccessPointProviderModule",  // Translate button
    "TranslateUiExtension",                // Translate UI
    "AutoTranslateModule",                 // Auto translate
    "EmojiKitchenBrowseExtension",         // Emoji Kitchen browser
    "JarvisAccessPointProviderModule",     // Writing tools / proofread button
    "JarvisExtension",                     // Writing tools
    "JarvisPromptExtension",               // Writing tools prompts
    "LlmGrpcModule",                       // Server LLM
)

// Settings entries for those features (matched against android:key).
private val ONLINE_SETTINGS = mapOf(
    "res/xml/settings.xml" to listOf(
        "settings_header_translate", "settings_header_sharing", "settings_header_rate_us",
        "settings_header_help_and_feedback",
    ),
    "res/xml/setting_expression.xml" to listOf(
        "pref_key_enable_conv2query", "enable_sticker_predictions_while_typing",
        "setting_emoji_kitchen_category_key_expression_settings",
    ),
    // Privacy: only the on-device options stay (Personalize for you, Delete learned words).
    "res/xml/setting_privacy.xml" to listOf(
        "enable_user_metrics", "user_enable_federated_training", "setting_privacy_voice_category_key",
    ),
)

// Texts that still promise those features.
private val TEXTS = mapOf(
    "Emojis, stickers & GIFs" to "Emojis",
    "Emojis, Stickers & GIFs" to "Emojis",
    "Search emojis, GIFs and more" to "Search emojis",
)

@Suppress("unused")
val removeNetworkAccessPatch = patch(
    name = "Remove network access",
    description = "Removes Gboard's network permissions and hides features that need the internet (GIFs, " +
        "stickers, Emoji Kitchen, Translate, writing tools, share/rate/help, usage sharing). Google Play " +
        "services and Speech Services are separate apps and keep their own access.",
    default = true,
) {
    compatibleWith(COMPATIBILITY_GBOARD)
    extendWith("extensions/extension.mpe")

    execute {
        // --- 1) No network permissions. Code that still tries gets an ordinary "offline" answer instead of
        //        the exceptions Android throws for a missing permission.
        resourceXml("AndroidManifest.xml").use { manifest ->
            val hits = manifest.elements().filter { e ->
                e.tag.startsWith("uses-permission") && e.attribute("android:name") in NETWORK_PERMISSIONS
            }.toList()
            if (hits.none { it.attribute("android:name") == "android.permission.INTERNET" }) {
                throw PatchException("Internet permission not found")
            }
            hits.forEach { it.remove() }
        }
        installNetGuard()
        disableHttpEngines()
        hookGboardPrefs()

        // --- 2) Never load the online-only modules: give each one a condition that is never met.
        val moduleClasses = mutableMapOf<String, String>() // name -> class
        classDefForEach { cd ->
            cd.methods.forEach { m ->
                m.implementation?.instructions?.forEach { i ->
                    val s = ((i as? ReferenceInstruction)?.reference as? StringReference)?.string ?: return@forEach
                    val n = s.removeSuffix(".onCreate")
                    if (n in ONLINE_MODULES) moduleClasses[n] = cd.type
                }
            }
        }
        val missing = ONLINE_MODULES - moduleClasses.keys
        if (missing.isNotEmpty()) throw PatchException("Online modules not found: $missing")

        // ModuleManager$ModuleInfo.moduleDef -> module definition class; its constructor takes the builder.
        val moduleInfo = classDefByOrNull("Lcom/google/android/libraries/inputmethod/module/ModuleManager\$ModuleInfo;")
            ?: throw PatchException("ModuleManager\$ModuleInfo not found")
        val defType = moduleInfo.fields.first { it.name == "moduleDef" }.type
        val defClass = classDefByOrNull(defType) ?: throw PatchException("module definition class not found")
        val ctor = defClass.methods.first { it.name == "<init>" && it.parameterTypes.size == 1 }
        val builderType = ctor.parameterTypes[0].toString()
        val builder = classDefByOrNull(builderType) ?: throw PatchException("module builder not found")
        val classField = builder.fields.filter { it.type == "Ljava/lang/Class;" }.map { it.name }.sorted()
        if (classField.size != 2) throw PatchException("module builder layout changed")
        // Conditions object: the builder field whose class has e(String, BiPredicate).
        val condField = builder.fields.firstOrNull { f ->
            classDefByOrNull(f.type)?.methods?.any { m ->
                m.parameterTypes.map(CharSequence::toString) == listOf("Ljava/lang/String;", "Ljava/util/function/BiPredicate;")
            } == true
        } ?: throw PatchException("module conditions field not found")
        val condType = condField.type
        val condAdd = classDefByOrNull(condType)!!.methods.first { m ->
            m.parameterTypes.map(CharSequence::toString) == listOf("Ljava/lang/String;", "Ljava/util/function/BiPredicate;")
        }.name
        val impl = classField[1] // the implementation class (both are the same for these modules)
        val checks = moduleClasses.values.toSet().joinToString("\n") { t ->
            "const-class v1, $t\nif-eq v0, v1, :mp_block"
        }
        // The constructor has no spare registers, so the work is done in a method of its own.
        mutableClassDefBy(defClass).apply {
            val helper = MutableMethod(
                ImmutableMethod(
                    type, "mpOnlineModule", listOf(ImmutableMethodParameter(builderType, null, null)), "V",
                    AccessFlags.PUBLIC.value or AccessFlags.STATIC.value, null, null, MutableMethodImplementation(4),
                ),
            )
            helper.addInstructions(
                0,
                """
                    invoke-static {}, $NO_NET_EXT->forceOffOnce()V
                    iget-object v0, p0, $builderType->$impl:Ljava/lang/Class;
                    $checks
                    return-void
                    :mp_block
                    sget-object v2, $NO_NET_EXT->NEVER:Ljava/util/function/BiPredicate;
                    const-string v1, "mp_online_feature"
                    iget-object v0, p0, $builderType->${condField.name}:$condType
                    if-nez v0, :mp_have
                    new-instance v0, $condType
                    invoke-direct {v0}, $condType-><init>()V
                    iput-object v0, p0, $builderType->${condField.name}:$condType
                    :mp_have
                    invoke-virtual {v0, v1, v2}, $condType->$condAdd(Ljava/lang/String;Ljava/util/function/BiPredicate;)V
                    return-void
                """,
            )
            methods.add(helper)
            methods.first { it.name == "<init>" && it.parameterTypes.size == 1 }
                .addInstructions(0, "invoke-static {p1}, $type->mpOnlineModule($builderType)V")
        }

        // --- 3) Settings entries for those features. Keys are string references (obfuscated names),
        //        so resolve them through values/strings.xml.
        val strings = mutableMapOf<String, String>()
        resourceXml("res/values/strings.xml").use { xml ->
            xml.elements("string").forEach { e ->
                val n = e.attribute("name") ?: return@forEach
                strings[n] = e.text
            }
        }
        val renamed = mutableSetOf<String>()
        listOf("res/values/strings.xml", "res/values-en-rGB/strings.xml", "res/values-en-rCA/strings.xml",
            "res/values-en-rAU/strings.xml", "res/values-en-rIN/strings.xml").forEach { path ->
            if (path != "res/values/strings.xml" && !resourceFile(path).exists()) return@forEach
            resourceXml(path).use { xml ->
                xml.elements("string").forEach { e ->
                    val was = e.text.replace("&amp;", "&")
                    TEXTS[was]?.let {
                        e.text = it
                        renamed += was
                    }
                }
            }
        }
        if (renamed != TEXTS.keys) throw PatchException("GIF texts not found: ${TEXTS.keys - renamed}")

        // The tabs under the emoji keyboard: Gboard asks a provider for the GIF and sticker ones, and
        // "no tab" is one of its answers.
        val gifTab = "Lcom/google/android/apps/inputmethod/libs/expression/extension/IGifKeyboardExtension;"
        val stickerTab = "Lcom/google/android/apps/inputmethod/libs/expression/extension/IStickerExtension;"
        var tabs = 0
        classDefForEach { cd ->
            cd.methods.forEach { m ->
                val insns = m.implementation?.instructions?.toList() ?: return@forEach
                if (m.parameterTypes.size != 4 || m.parameterTypes[2].toString() != "Landroid/view/inputmethod/EditorInfo;") return@forEach
                val classes = insns.filter { it.opcode == Opcode.CONST_CLASS }
                    .map { ((it as ReferenceInstruction).reference as com.android.tools.smali.dexlib2.iface.reference.TypeReference).type }
                if (gifTab !in classes || stickerTab !in classes) return@forEach
                val none = insns.filter { it.opcode == Opcode.SGET_OBJECT }
                    .map { (it as ReferenceInstruction).reference as com.android.tools.smali.dexlib2.iface.reference.FieldReference }
                    .distinctBy { it.type }
                    .single { classDefByOrNull(it.type)?.superclass == m.returnType }
                mutableClassDefBy(cd).methods.single {
                    it.name == m.name && it.parameterTypes.map(CharSequence::toString) == m.parameterTypes.map(CharSequence::toString) &&
                        it.returnType == m.returnType
                }.addInstructions(0, "sget-object p0, ${none.definingClass}->${none.name}:${none.type}\nreturn-object p0")
                tabs++
            }
        }
        if (tabs != 1) throw PatchException("GIF tab not found ($tabs)")

        fun keyOf(raw: String) = if (raw.startsWith("@string/")) strings[raw.removePrefix("@string/")] ?: raw else raw
        ONLINE_SETTINGS.forEach { (path, keys) ->
            resourceXml(path).use { xml ->
                val hits = xml.elements().filter { e ->
                    e.attribute("android:key")?.let { keyOf(it) in keys } == true
                }.toList()
                if (hits.size != keys.size) {
                    throw PatchException("Online settings in $path: found ${hits.size} of ${keys.size}")
                }
                hits.forEach { it.remove() }
            }
        }
    }
}

/**
 * Routes every outgoing connection in Gboard through NetGuard (HTTP requests, URLs, sockets, host
 * lookups), and its connectivity checks and job scheduling through NoNetwork.
 */
private fun installNetGuard() {
    var sites = 0
    classDefForEach { cd ->
        if (cd.type.startsWith("Lapp/template/extension/")) return@classDefForEach
        val hit = cd.methods.any { m -> m.implementation?.instructions?.any { guardKind(it) != null } == true }
        if (!hit) return@classDefForEach
        mutableClassDefBy(cd).methods.forEach { m ->
            val insns = m.implementation?.instructions?.toList() ?: return@forEach
            val edits = insns.withIndex().mapNotNull { (i, insn) -> guardKind(insn)?.let { i to it } }
            edits.sortedByDescending { it.first }.forEach { (i, kind) ->
                if (kind == "replace") {
                    val c = insns[i] as FiveRegisterInstruction // plain calls only, see guardKind
                    val regs = listOf(c.registerC, c.registerD, c.registerE).take(c.registerCount).joinToString { "v$it" }
                    m.replaceInstruction(i, "invoke-static {$regs}, ${replacement(insns[i])}")
                    sites++
                    return@forEach
                }
                val call = insns[i] as FiveRegisterInstruction
                val (reg, smali) = when (kind) {
                    "str" -> call.registerD to "url(Ljava/lang/String;)Ljava/lang/String;"
                    "urlRecv" -> call.registerC to "url(Ljava/net/URL;)Ljava/net/URL;"
                    "urlArg" -> call.registerD to "url(Ljava/net/URL;)Ljava/net/URL;"
                    "host" -> call.registerD to "host(Ljava/lang/String;)Ljava/lang/String;"
                    "addr" -> call.registerD to "addr(Ljava/net/InetAddress;)Ljava/net/InetAddress;"
                    else -> call.registerD to "address(Ljava/net/SocketAddress;)Ljava/net/SocketAddress;"
                }
                if (reg > 15) throw PatchException("NetGuard: register v$reg too high in ${cd.type}->${m.name}")
                m.insertInPath(i, "invoke-static {v$reg}, $NET_GUARD->$smali\nmove-result-object v$reg")
                sites++
            }
        }
    }
    if (sites < 40) throw PatchException("NetGuard: only $sites network call sites found")
}

private fun guardKind(insn: com.android.tools.smali.dexlib2.iface.instruction.Instruction): String? {
    val op = insn.opcode
    if (replacement(insn) != null) {
        if (insn !is FiveRegisterInstruction) throw PatchException("NetGuard: unexpected call shape")
        return "replace"
    }
    if (op != Opcode.INVOKE_VIRTUAL && op != Opcode.INVOKE_SUPER && op != Opcode.INVOKE_INTERFACE) return null
    val ref = (insn as ReferenceInstruction).reference as? MethodReference ?: return null
    val params = ref.parameterTypes.map(CharSequence::toString)
    return when {
        (ref.name == "newUrlRequestBuilder" || ref.name == "newBidirectionalStreamBuilder") &&
            params.firstOrNull() == "Ljava/lang/String;" -> "str"
        (ref.name == "openConnection" || ref.name == "openStream") && ref.definingClass == "Ljava/net/URL;" -> "urlRecv"
        ref.name == "openConnection" && params.firstOrNull() == "Ljava/net/URL;" -> "urlArg"
        ref.name == "connect" && params.firstOrNull() == "Ljava/net/SocketAddress;" &&
            (ref.definingClass == "Ljava/net/Socket;" || ref.definingClass == "Ljavax/net/ssl/SSLSocket;") -> "sock"
        ref.name == "createSocket" && params.firstOrNull() == "Ljava/lang/String;" -> "host"
        ref.name == "createSocket" && params.firstOrNull() == "Ljava/net/InetAddress;" -> "addr"
        else -> null
    }
}

/** The stand-in for calls that need a network permission: same arguments, the receiver first. */
private fun replacement(insn: com.android.tools.smali.dexlib2.iface.instruction.Instruction): String? {
    val ref = (insn as? ReferenceInstruction)?.reference as? MethodReference ?: return null
    val params = ref.parameterTypes.joinToString("")
    return when (ref.definingClass) {
        "Landroid/net/ConnectivityManager;" -> "$NO_NETWORK->${ref.name}(${ref.definingClass}$params)${ref.returnType}"
        "Landroid/app/job/JobScheduler;" ->
            if (ref.name == "schedule") "$NO_NETWORK->schedule(${ref.definingClass}$params)${ref.returnType}" else null
        "Ljava/net/InetAddress;" -> when (ref.name) {
            "getByName" -> "$NET_GUARD->byName($params)${ref.returnType}"
            "getAllByName" -> "$NET_GUARD->allByName($params)${ref.returnType}"
            else -> null
        }
        else -> null
    }
}

/**
 * The native HTTP engines (Play services' Cronet and Android's HttpEngine) check the network on their
 * own threads, outside Gboard's code. Report them as unavailable: Gboard already handles phones
 * without them.
 */
private fun disableHttpEngines() {
    listOf(
        "Lcom/google/android/gms/net/PlayServicesCronetProvider;",
        "Lorg/chromium/net/impl/HttpEngineNativeProvider;",
    ).forEach { type ->
        val cd = classDefByOrNull(type) ?: throw PatchException("HTTP engine provider $type not found")
        mutableClassDefBy(cd).methods.apply {
            single { it.name == "isEnabled" && it.parameterTypes.isEmpty() }
                .addInstructions(0, "const/4 v0, 0x0\nreturn v0")
            single { it.name == "createBuilder" && it.parameterTypes.isEmpty() }.addInstructions(
                0,
                """
                    new-instance v0, Ljava/lang/IllegalStateException;
                    invoke-direct {v0}, Ljava/lang/IllegalStateException;-><init>()V
                    throw v0
                """,
            )
        }
    }
}
