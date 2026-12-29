/*
 * Which flags turn on Gboard's own "smart dictation" stack, and the com.google.android.tts package
 * query, follow Gboard-patches by jasonwu1994 (GPLv3): https://github.com/jasonwu1994/Gboard-patches
 * The incognito part follows adobo by jkennethcarino (GPLv3): https://github.com/jkennethcarino/adobo
 */
package app.template.patches.gboard.voice

import app.morphe.patcher.extensions.InstructionExtensions.addInstructions
import app.morphe.patcher.extensions.InstructionExtensions.addInstructionsWithLabels
import app.morphe.patcher.extensions.InstructionExtensions.getInstruction
import app.morphe.patcher.extensions.InstructionExtensions.replaceInstruction
import app.morphe.patcher.patch.PatchException
import app.morphe.patcher.patch.classDefByOrNull
import app.morphe.patcher.patch.classDefForEach
import app.morphe.patcher.patch.mutableClassDefBy
import app.morphe.patcher.patch.packageMetadata
import app.morphe.patcher.patch.patch
import app.morphe.patcher.patch.resourceFile
import app.morphe.patcher.patch.resourceXml
import app.morphe.patcher.util.smali.ExternalLabel
import com.android.tools.smali.dexlib2.AccessFlags
import com.android.tools.smali.dexlib2.Opcode
import com.android.tools.smali.dexlib2.iface.ClassDef
import com.android.tools.smali.dexlib2.iface.Method
import com.android.tools.smali.dexlib2.iface.instruction.FiveRegisterInstruction
import com.android.tools.smali.dexlib2.iface.instruction.Instruction
import com.android.tools.smali.dexlib2.iface.instruction.NarrowLiteralInstruction
import com.android.tools.smali.dexlib2.iface.instruction.OneRegisterInstruction
import com.android.tools.smali.dexlib2.iface.instruction.ReferenceInstruction
import com.android.tools.smali.dexlib2.iface.instruction.TwoRegisterInstruction
import com.android.tools.smali.dexlib2.iface.reference.FieldReference
import com.android.tools.smali.dexlib2.iface.reference.MethodReference
import com.android.tools.smali.dexlib2.iface.reference.StringReference

private const val EXT = "Lapp/template/extension/gboard"
private const val DATA_EXT = "$EXT/VoiceData;"
private const val LOG_EXT = "$EXT/VoiceDiagnostics;"
private const val LEARN_EXT = "$EXT/VoiceLearning;"
private const val FOCUS_EXT = "$EXT/AudioFocusGuard;"
private const val INCOGNITO_EXT = "$EXT/IncognitoVoice;"
private const val LOG_ACTIVITY = "app.template.extension.gboard.VoiceLogActivity"
private const val SPEECH_SERVICES_PACKAGE = "com.google.android.tts"
private const val DICTATION_LIB = "lib/arm64-v8a/libdictation_jni.so"

/**
 * Gboard's own flags, all off by default, that are turned on by changing their default value where
 * Gboard defines them. Nothing else about them is touched.
 */
private val FLAGS_ON = listOf(
    // Assistant voice typing module (the rainbow mic and its text handling).
    "enable_nga",
    // The mic key uses the smart dictation stack inside Gboard.
    "handle_fallback_inside_sd_stack",
    // Advanced features: automatic punctuation and capitals, voice commands, spoken emoji.
    "enable_advanced_features_in_consolidated_sd_stack",
    // Gboard's own fixes for spaces around punctuation.
    "enable_punctuation_spacing_normalization",
    "strip_left_context_trailing_whitespace_for_last_punctuation",
    // Faster lookup of alternative words, and fewer repeated questions to Speech Services.
    "use_trie_for_speech_alternatives",
    "cache_and_coalesce_sbg_availability_checks",
    // Learning from corrections, kept on the phone.
    "enable_nga_data_share",
    "enable_handle_input_context_reloaded",
)

private val VOICE_PAGES = listOf("res/xml/setting_voice.xml", "res/xml/setting_traditional_voice.xml")

private object ResourceAnchor

private fun Instruction.string() = ((this as? ReferenceInstruction)?.reference as? StringReference)?.string
private fun Instruction.method() = (this as? ReferenceInstruction)?.reference as? MethodReference
private fun Instruction.field() = (this as? ReferenceInstruction)?.reference as? FieldReference
private fun Method.params() = parameterTypes.map(CharSequence::toString)
private fun FieldReference.smali() = "$definingClass->$name:$type"
private fun MethodReference.smali() = "$definingClass->$name(${parameterTypes.joinToString("")})$returnType"

@Suppress("unused")
val offlineVoiceTypingPatch = patch(
    name = "Offline advanced voice typing",
    description = "Turns on Gboard's own advanced voice typing (automatic punctuation, voice commands, " +
        "spoken emoji) with on-device recognition from Speech Services by Google. Google's server " +
        "recognizer is never used. Needs Speech Services by Google with its offline language installed.",
    default = true,
) {
    compatibleWith(COMPATIBILITY_GBOARD)
    extendWith("extensions/extension.mpe")

    execute {
        fun methodsWithString(vararg strings: String): List<Pair<ClassDef, Method>> {
            val found = mutableListOf<Pair<ClassDef, Method>>()
            classDefForEach { cd ->
                cd.methods.forEach { m ->
                    val ss = m.implementation?.instructions?.mapNotNull { it.string() }?.toSet() ?: return@forEach
                    if (strings.all { it in ss }) found += cd to m
                }
            }
            return found
        }
        fun mutable(cd: ClassDef, m: Method) = mutableClassDefBy(cd).methods.first {
            it.name == m.name && it.params() == m.params() && it.returnType == m.returnType
        }
        fun enumValue(type: String, name: String): FieldReference {
            val insns = (classDefByOrNull(type) ?: throw PatchException("Class not found: $type"))
                .methods.first { it.name == "<clinit>" }.implementation!!.instructions.toList()
            val s = insns.indexOfFirst { it.string() == name }
            if (s < 0) throw PatchException("$name not found in $type")
            return insns.drop(s).first { it.opcode == Opcode.SPUT_OBJECT }.field()!!
        }

        // ================= 1) Flags: change the default where Gboard defines the flag =================
        val pending = FLAGS_ON.toMutableSet()
        val flagClasses = mutableListOf<ClassDef>()
        classDefForEach { cd ->
            val clinit = cd.methods.firstOrNull { it.name == "<clinit>" } ?: return@classDefForEach
            if (clinit.implementation?.instructions?.any { it.string() in pending } == true) flagClasses += cd
        }
        flagClasses.forEach { cd ->
            val clinit = mutableClassDefBy(cd).methods.first { it.name == "<clinit>" }
            val insns = clinit.implementation!!.instructions.toList()
            // (index of the factory call, register holding the default)
            val sites = mutableListOf<Pair<Int, Int>>()
            insns.forEachIndexed { i, insn ->
                val name = insn.string() ?: return@forEachIndexed
                if (name !in pending) return@forEachIndexed
                val call = (i + 1..minOf(i + 3, insns.lastIndex)).firstOrNull { j ->
                    insns[j].opcode == Opcode.INVOKE_STATIC &&
                        insns[j].method()!!.parameterTypes.map(CharSequence::toString) == listOf("Ljava/lang/String;", "Z")
                } ?: throw PatchException("Flag $name is not a plain on/off flag")
                val reg = (insns[call] as FiveRegisterInstruction).registerD
                // The default must be "off" right now: the last value put in that register is 0.
                val last = (call - 1 downTo 0).firstOrNull { j ->
                    (insns[j] as? OneRegisterInstruction)?.registerA == reg && insns[j].opcode.setsRegister()
                } ?: throw PatchException("Default of flag $name not found")
                if ((insns[last] as? NarrowLiteralInstruction)?.narrowLiteral != 0) {
                    throw PatchException("Flag $name is not off by default")
                }
                if (insns[call + 1].opcode != Opcode.MOVE_RESULT_OBJECT || reg > 15) {
                    throw PatchException("Flag $name has an unexpected shape")
                }
                sites += call to reg
                pending -= name
            }
            // "on" just for this one call; the register goes back to 0 for the flags that follow.
            sites.sortedByDescending { it.first }.forEach { (call, reg) ->
                clinit.addInstructions(call + 2, "const/4 v$reg, 0x0")
                clinit.insertInPath(call, "const/4 v$reg, 0x1")
            }
        }
        if (pending.isNotEmpty()) throw PatchException("Flags not found: $pending")

        // ================= 2) Voice log: keep Gboard's own voice typing log lines =================
        mutableClassDefBy(LOG_EXT).methods.first { it.name == "patched" }.addInstructions(0, "const/4 v0, 0x1\nreturn v0")
        // Every call on Gboard's logger ends in one private (String format, Object[] args) method.
        val logClasses = mutableListOf<Pair<ClassDef, String>>()
        classDefForEach { cd ->
            val t = cd.methods.firstOrNull { m ->
                m.name == "t" && m.returnType == "V" && m.params() == listOf("Ljava/lang/String;")
            } ?: return@classDefForEach
            val central = t.implementation?.instructions?.firstNotNullOfOrNull { i ->
                i.method()?.takeIf {
                    i.opcode == Opcode.INVOKE_DIRECT && it.definingClass == cd.type && it.returnType == "V" &&
                        it.parameterTypes.map(CharSequence::toString) == listOf("Ljava/lang/String;", "[Ljava/lang/Object;")
                }
            } ?: return@classDefForEach
            logClasses += cd to central.name
        }
        var logHooks = 0
        logClasses.forEach { (cd, name) ->
            mutableClassDefBy(cd).methods.filter { m ->
                m.name == name && m.params() == listOf("Ljava/lang/String;", "[Ljava/lang/Object;")
            }.forEach { m ->
                m.addInstructions(0, "invoke-static/range {p1 .. p2}, $LOG_EXT->log(Ljava/lang/String;[Ljava/lang/Object;)V")
                logHooks++
            }
        }
        if (logHooks == 0) throw PatchException("Gboard logger not found")

        // ================= 3) Google's server recognizer (S3) is never used =================
        // a) It is not offered as a fallback.
        val listBuilders = methodsWithString("S3 is available. [SD]")
        if (listBuilders.size != 1) throw PatchException("Fallback provider list not found (${listBuilders.size})")
        lateinit var s3: FieldReference
        mutable(listBuilders[0].first, listBuilders[0].second).apply {
            val insns = implementation!!.instructions.toList()
            val log = insns.indexOfFirst { it.string() == "S3 is available. [SD]" }
            val add = (log until minOf(log + 8, insns.size)).firstOrNull { j ->
                insns[j].opcode == Opcode.INVOKE_INTERFACE && insns[j].method()!!.let {
                    it.definingClass == "Ljava/util/List;" && it.name == "add"
                }
            } ?: throw PatchException("S3 fallback entry not found")
            if (insns[add + 1].opcode == Opcode.MOVE_RESULT) throw PatchException("Unexpected fallback list shape")
            s3 = (log until add).firstNotNullOfOrNull { j ->
                insns[j].field()?.takeIf { insns[j].opcode == Opcode.SGET_OBJECT }
            } ?: throw PatchException("S3 provider constant not found")
            replaceInstruction(add, "nop")
        }
        // b) When Speech Services can't serve a language, no provider is chosen instead of S3.
        val selectors = methodsWithString("SBG path failed. Reason: %s. Trying S3 path. [SD]")
        if (selectors.isEmpty()) throw PatchException("Provider selection not found")
        selectors.forEach { (cd, m) ->
            mutable(cd, m).apply {
                val insns = implementation!!.instructions.toList()
                val log = insns.indexOfFirst { it.string() == "SBG path failed. Reason: %s. Trying S3 path. [SD]" }
                val s3Read = (log until insns.size).firstOrNull { j ->
                    insns[j].opcode == Opcode.SGET_OBJECT && insns[j].field()!!.let {
                        it.definingClass == s3.definingClass && it.name == s3.name
                    }
                } ?: throw PatchException("S3 selection not found")
                val none = (s3Read + 1 until minOf(s3Read + 6, insns.size)).firstNotNullOfOrNull { j ->
                    insns[j].field()?.takeIf {
                        insns[j].opcode == Opcode.SGET_OBJECT && it.definingClass == s3.definingClass && it.name != s3.name
                    }
                } ?: throw PatchException("'No provider' constant not found")
                val reg = (insns[s3Read] as OneRegisterInstruction).registerA
                replaceInstruction(s3Read, "sget-object v$reg, ${none.smali()}")
            }
        }
        // c) Its client can never start or be given audio.
        val s3Clients = methodsWithString("S3AsrClient, id = ").map { it.first.type }.toSet()
        if (s3Clients.size != 1) throw PatchException("S3 client not found (${s3Clients.size})")
        listOf("#start [SD]", "#processAudio bytes=%d [SD]").forEach { log ->
            val targets = methodsWithString(log).filter { (cd, m) -> cd.type in s3Clients && m.returnType == "V" }
            if (targets.isEmpty()) throw PatchException("S3 client method for '$log' not found")
            targets.forEach { (cd, m) -> mutable(cd, m).addInstructions(0, "return-void") }
        }

        // ================= 4) Speech Services =================
        // a) Its offline English is en-US: use it for every English variant.
        var localeHooks = 0
        classDefForEach { cd ->
            val isConfig = cd.methods.any { m ->
                m.name == "toString" && m.implementation?.instructions?.any {
                    it.string()?.startsWith("SbgAsrConfig: {initialLocale: ") == true
                } == true
            }
            if (!isConfig) return@classDefForEach
            mutableClassDefBy(cd).methods.filter { it.name == "<init>" }.forEach { ctor ->
                val params = ctor.params()
                val idx = params.indexOf("Ljava/util/Locale;")
                if (idx < 0) return@forEach
                if (params.take(idx).any { it == "J" || it == "D" }) throw PatchException("Unexpected Speech Services config")
                val p = "p${idx + 1}"
                ctor.addInstructions(
                    0,
                    "invoke-static {$p}, $DATA_EXT->sbgLocale(Ljava/util/Locale;)Ljava/util/Locale;\nmove-result-object $p",
                )
                localeHooks++
            }
        }
        if (localeHooks == 0) throw PatchException("Speech Services config not found")

        // b) Gboard asks Speech Services whether its offline model has spoken punctuation and offensive
        //    word masking. The downloadable English model doesn't, so the answer is "language not
        //    supported". Gboard's own files do that work, so the question no longer names any feature.
        val features = listOf("FEATURE_SPOKEN_PUNCTUATION", "FEATURE_OFFENSIVE_WORD_MASKING")
        val featureEnum = methodsWithString(*features.toTypedArray(), "FEATURE_LANG_ID")
            .singleOrNull { it.second.name == "<clinit>" }?.first ?: throw PatchException("Speech feature list not found")
        val needed = features.map { enumValue(featureEnum.type, it) }
        val holders = mutableListOf<FieldReference>()
        classDefForEach { cd ->
            val insns = cd.methods.firstOrNull { it.name == "<clinit>" }?.implementation?.instructions?.toList()
                ?: return@classDefForEach
            if (insns.size != 6) return@classDefForEach
            val reads = insns.filter { it.opcode == Opcode.SGET_OBJECT }.map { it.field()!! }
            if (reads.size != 2 || !needed.all { n -> reads.any { it.name == n.name && it.definingClass == n.definingClass } }) {
                return@classDefForEach
            }
            holders += insns.first { it.opcode == Opcode.SPUT_OBJECT }.field()!!
        }
        val holder = holders.singleOrNull() ?: throw PatchException("Required speech features not found (${holders.size})")
        val checker = "com/google/android/libraries/inputmethod/voice/smartdictation/service/sbg/SbgChecker"
        var availability = 0
        classDefForEach { cd ->
            if (cd.methods.none { m -> m.implementation?.instructions?.any { it.string() == checker } == true }) return@classDefForEach
            cd.methods.forEach { m ->
                val insns = m.implementation?.instructions?.toList() ?: return@forEach
                val read = insns.indexOfFirst {
                    it.opcode == Opcode.SGET_OBJECT && it.field()!!.let { f ->
                        f.definingClass == holder.definingClass && f.name == holder.name
                    }
                }
                if (read < 0) return@forEach
                val reg = (insns[read] as OneRegisterInstruction).registerA
                val empty = classDefByOrNull(holder.type)?.methods?.singleOrNull { cm ->
                    AccessFlags.STATIC.isSet(cm.accessFlags) && cm.returnType == holder.type &&
                        cm.params() == listOf("Ljava/util/Collection;")
                } ?: throw PatchException("List factory not found for ${holder.type}")
                if (reg > 15) throw PatchException("Unexpected availability request registers")
                mutable(cd, m).addInstructions(
                    read + 1,
                    """
                        invoke-static {}, Ljava/util/Collections;->emptyList()Ljava/util/List;
                        move-result-object v$reg
                        invoke-static {v$reg}, ${holder.type}->${empty.name}(Ljava/util/Collection;)${holder.type}
                        move-result-object v$reg
                    """,
                )
                availability++
            }
        }
        if (availability != 1) throw PatchException("Speech Services availability request not found ($availability)")

        // c) Let Gboard see Speech Services (Android 11+ package visibility).
        resourceXml("AndroidManifest.xml").use { manifest ->
            val root = manifest.elements("manifest").first()
            val queries = manifest.elements("queries").firstOrNull() ?: root.appendChild("queries") {}
            if (manifest.elements("package").none { it.attribute("android:name") == SPEECH_SERVICES_PACKAGE }) {
                queries.appendChild("package") { setAttribute("android:name", SPEECH_SERVICES_PACKAGE) }
            }
        }

        // ================= 5) Gboard's formatter: its library and its files, inside the APK =================
        fun resource(name: String) = ResourceAnchor::class.java.classLoader.getResourceAsStream(name)
        // a) The library Gboard gets as a Play Store add-on ("dictation" split). Gboard's own loader
        //    finds it in the APK like any other of its libraries.
        resourceFile(DICTATION_LIB).let { out ->
            if (!out.exists()) {
                val lib = resource("gboard/$DICTATION_LIB") ?: throw PatchException(
                    "This build doesn't carry libdictation_jni.so. Patch the APK bundle that includes " +
                        "split_dictation_feature_split.apk, or use a build with the library.",
                )
                out.parentFile.mkdirs()
                lib.use { i -> out.outputStream().use { o -> i.copyTo(o) } }
            }
        }
        //    Gboard keeps its libraries uncompressed inside the APK; an added one isn't stored that way,
        //    so Android unpacks the libraries at install instead (its standard mode).
        resourceXml("AndroidManifest.xml").use { manifest ->
            manifest.elements("application").first().setAttribute("android:extractNativeLibs", "true")
            // A single APK has no density add-on; don't let the installer wait for one.
            manifest.elements("manifest").first().apply {
                if (attribute("android:requiredSplitTypes") != null) removeAttribute("android:requiredSplitTypes")
                if (attribute("android:splitTypes") != null) removeAttribute("android:splitTypes")
            }
            manifest.elements("meta-data").filter { it.attribute("android:name") == "com.android.vending.splits.required" }
                .toList().forEach { it.remove() }
        }
        //    Gboard only tries to load it once the Play Store reports that add-on as installed. The
        //    library is in the APK now, so that report counts as given; the load itself stays Gboard's.
        val gateLog = "Dictation is not enabled because native split is not loaded. [SD]"
        val gates = methodsWithString(gateLog)
        if (gates.size != 1) throw PatchException("Dictation library check not found (${gates.size})")
        val gate = gates[0].second.implementation!!.instructions.toList()
        val ready = (gate.indexOfFirst { it.string() == gateLog } downTo 0).firstNotNullOfOrNull { i ->
            gate[i].method()?.takeIf {
                gate[i].opcode == Opcode.INVOKE_STATIC && it.returnType == "Z" && it.parameterTypes.isEmpty()
            }
        } ?: throw PatchException("Dictation library readiness check not found")
        val readyCd = classDefByOrNull(ready.definingClass) ?: throw PatchException("Dictation library readiness class missing")
        mutableClassDefBy(readyCd).methods.single { it.name == ready.name && it.returnType == "Z" && it.parameterTypes.isEmpty() }.apply {
            val insns = implementation!!.instructions.toList()
            val installed = insns.indices.firstOrNull { i ->
                insns[i].opcode == Opcode.INVOKE_STATIC && insns[i].method()!!.let { it.returnType == "Z" && it.parameterTypes.size == 1 } &&
                    insns[i + 1].opcode == Opcode.MOVE_RESULT && insns[i + 2].opcode == Opcode.IF_EQZ
            } ?: throw PatchException("Add-on installed check not found")
            // The library load must still follow, as Gboard wrote it.
            if (insns.drop(installed + 3).none { it.method()?.name == "booleanValue" }) throw PatchException("Unexpected dictation library check")
            val reg = (insns[installed + 1] as OneRegisterInstruction).registerA
            addInstructions(installed + 2, "const/4 v$reg, 0x1")
        }
        // b) The files it reads (Google's, about 5 MB): from this bundle, or downloaded from Google's
        //    own location while patching. Gboard itself never goes online for them.
        FORMATTER_FILE_HASHES.keys.forEach { name ->
            val out = resourceFile("assets/mp_sd/en/$name")
            out.parentFile.mkdirs()
            val bundled = resource("gboard/sd/en/$name")
            if (bundled != null) bundled.use { i -> out.outputStream().use { o -> i.copyTo(o) } }
            else downloadGoogleFile("$FORMATTER_FILES$name", FORMATTER_FILE_HASHES.getValue(name), out)
        }
        // c) "Are all files there?": a bundled file counts as there.
        val checks = methodsWithString("File is not available, fileId: %s [SD]")
        if (checks.size != 1) throw PatchException("Formatter file check not found (${checks.size})")
        mutable(checks[0].first, checks[0].second).apply {
            val insns = implementation!!.instructions.toList()
            val log = insns.indexOfFirst { it.string() == "File is not available, fileId: %s [SD]" }
            val list = (log downTo 0).firstOrNull { j ->
                insns[j].opcode == Opcode.INVOKE_STATIC && insns[j].method()!!.let {
                    it.returnType == "Ljava/util/List;" && it.parameterTypes.map(CharSequence::toString) == listOf("Ljava/util/Locale;")
                }
            } ?: throw PatchException("Formatter file list not found")
            val loopHead = (list until log).firstOrNull { j ->
                insns[j].opcode == Opcode.INVOKE_INTERFACE && insns[j].method()!!.name == "hasNext"
            } ?: throw PatchException("Formatter file loop not found")
            val idRead = (loopHead until log).firstOrNull { j ->
                insns[j].opcode == Opcode.IGET_OBJECT && insns[j].field()!!.type == "Ljava/lang/String;"
            } ?: throw PatchException("Formatter file id not found")
            val idReg = (insns[idRead] as TwoRegisterInstruction).registerA
            // Scratch register: the one the very next call's result overwrites.
            val next = (idRead + 1 until minOf(idRead + 4, log)).firstOrNull { insns[it].opcode == Opcode.MOVE_RESULT }
                ?: throw PatchException("Unexpected formatter file loop")
            val scratch = (insns[next] as OneRegisterInstruction).registerA
            val readsScratch = (idRead + 1 until next).any { j ->
                (insns[j] as? FiveRegisterInstruction)?.let { f ->
                    listOf(f.registerC, f.registerD, f.registerE, f.registerF, f.registerG).take(f.registerCount).contains(scratch)
                } == true
            }
            if (scratch == idReg || readsScratch || scratch > 15 || idReg > 15) throw PatchException("No scratch register in formatter file loop")
            addInstructionsWithLabels(
                idRead + 1,
                """
                    invoke-static {v$idReg}, $DATA_EXT->available(Ljava/lang/String;)Z
                    move-result v$scratch
                    if-nez v$scratch, :mp_next_file
                """,
                ExternalLabel("mp_next_file", getInstruction(loopHead)),
            )
        }
        // d) "Where is this file?": the bundled copy.
        val lookups = methodsWithString("Model doesn't exist for ", "getFileUri(...)")
        if (lookups.size != 1) throw PatchException("Formatter file lookup not found (${lookups.size})")
        lookups.forEach { (cd, m) ->
            val params = m.params()
            if (params.size != 3 || params[0] != "Ljava/util/Locale;" || params[1] != "Ljava/lang/String;" ||
                AccessFlags.STATIC.isSet(m.accessFlags) || m.returnType != "Ljava/lang/Object;" ||
                m.implementation!!.registerCount - 4 < 1
            ) throw PatchException("Unexpected formatter file lookup")
            mutable(cd, m).apply {
                addInstructionsWithLabels(
                    0,
                    """
                        invoke-static {p1, p2}, $DATA_EXT->uri(Ljava/util/Locale;Ljava/lang/String;)Landroid/net/Uri;
                        move-result-object v0
                        if-eqz v0, :mp_original
                        return-object v0
                    """,
                    ExternalLabel("mp_original", getInstruction(0)),
                )
            }
        }

        // ================= 6) Learning from corrections =================
        // Gboard compares how words sound, with a small pronunciation file it normally downloads.
        resourceFile("assets/mp_g2p/en-US.zip").let { out ->
            out.parentFile.mkdirs()
            val bundled = resource("gboard/g2p/en-US.zip")
            if (bundled != null) bundled.use { i -> out.outputStream().use { o -> i.copyTo(o) } }
            else downloadGoogleFile(PRONUNCIATION_FILE, PRONUNCIATION_FILE_HASH, out)
        }
        val learnSites = methodsWithString("maybeInit", "DataShare disabled by flag. [SDG]")
        if (learnSites.size != 1) throw PatchException("Correction learning not found (${learnSites.size})")
        val (learnCd, learnStart) = learnSites[0]
        // Nothing is learned in incognito: Gboard's own "is the keyboard incognito" check.
        val incognitoDumps = methodsWithString("incognitoMode = ")
        if (incognitoDumps.size != 1) throw PatchException("Incognito state not found (${incognitoDumps.size})")
        val incognitoState = incognitoDumps[0].second.implementation!!.instructions.toList().let { l ->
            l.take(l.indexOfFirst { it.string() == "incognitoMode = " }).last {
                it.opcode == Opcode.IGET_BOOLEAN && it.field()!!.definingClass == incognitoDumps[0].first.type
            }.field()!!
        }
        val isIncognito = incognitoDumps[0].first.methods.singleOrNull { m ->
            AccessFlags.STATIC.isSet(m.accessFlags) && m.returnType == "Z" && m.parameterTypes.isEmpty() &&
                m.implementation?.instructions?.any {
                    it.opcode == Opcode.IGET_BOOLEAN && it.field()!!.name == incognitoState.name &&
                        it.field()!!.definingClass == incognitoState.definingClass
                } == true
        } ?: throw PatchException("Incognito check not found")
        mutable(learnCd, learnStart).apply {
            if (returnType != "V" || implementation!!.registerCount - 1 - parameterTypes.size < 1) {
                throw PatchException("Correction learning has an unexpected shape")
            }
            addInstructionsWithLabels(
                0,
                """
                    invoke-static {}, ${isIncognito.definingClass}->${isIncognito.name}()Z
                    move-result v0
                    if-eqz v0, :mp_learn
                    return-void
                """,
                ExternalLabel("mp_learn", getInstruction(0)),
            )
        }
        val sounds = learnCd.methods.singleOrNull {
            !AccessFlags.STATIC.isSet(it.accessFlags) && it.returnType == "Ljava/lang/String;" &&
                it.params() == listOf("Ljava/lang/String;")
        } ?: throw PatchException("Pronunciation file lookup not found")
        mutable(learnCd, sounds).apply {
            if (implementation!!.registerCount < 3) throw PatchException("No free register in pronunciation file lookup")
            addInstructionsWithLabels(
                0,
                """
                    invoke-static {p1}, $LEARN_EXT->soundsFolder(Ljava/lang/String;)Ljava/lang/String;
                    move-result-object v0
                    if-eqz v0, :mp_sounds
                    return-object v0
                """,
                ExternalLabel("mp_sounds", getInstruction(0)),
            )
        }

        // ================= 7) Switches of our own: read from Gboard's settings store =================
        hookGboardPrefs()

        // a) "Keep other audio playing": Gboard's audio focus calls go through AudioFocusGuard.
        var focusSites = 0
        val focusClasses = mutableListOf<ClassDef>()
        classDefForEach { cd ->
            if (cd.type.startsWith("$EXT/")) return@classDefForEach
            if (cd.methods.any { m -> m.implementation?.instructions?.any { focusCall(it) != null } == true }) focusClasses += cd
        }
        focusClasses.forEach { cd ->
            mutableClassDefBy(cd).methods.forEach { m ->
                val insns = m.implementation?.instructions?.toList() ?: return@forEach
                insns.withIndex().filter { focusCall(it.value) != null }.reversed().forEach { (i, insn) ->
                    val call = insn as FiveRegisterInstruction
                    m.replaceInstruction(
                        i,
                        "invoke-static {v${call.registerC}, v${call.registerD}}, $FOCUS_EXT->${focusCall(insn)}" +
                            "(Landroid/media/AudioManager;Landroid/media/AudioFocusRequest;)I",
                    )
                    focusSites++
                }
            }
        }
        if (focusSites < 2) throw PatchException("Audio focus calls not found ($focusSites)")

        // b) "Voice typing in incognito".
        allowIncognitoVoice { methodsWithString(it) }

        // ================= 8) Settings: Voice typing page =================
        val packageName = packageMetadata.packageName
        resourceXml("AndroidManifest.xml").use { manifest ->
            manifest.elements("application").first().appendChild("activity") {
                setAttribute("android:name", LOG_ACTIVITY)
                setAttribute("android:exported", "false")
                setAttribute("android:excludeFromRecents", "true")
                setAttribute("android:theme", "@android:style/Theme.Translucent.NoTitleBar")
            }
        }
        val names = mutableMapOf<String, String>()
        resourceXml("res/values/strings.xml").use { xml ->
            xml.elements("string").forEach { e -> e.attribute("name")?.let { names[it] = e.text } }
        }
        VOICE_PAGES.forEach { path ->
            resourceXml(path).use { xml ->
                val screen = xml.elements("PreferenceScreen").first()
                fun key(raw: String?) = raw?.let { if (it.startsWith("@string/")) names[it.removePrefix("@string/")] ?: it else it }
                // Rows name a flag together with its default ("flag=false"). Gboard refuses a flag whose
                // default differs between code and XML, so the XML follows the changed default.
                xml.elements("extra").forEach { e ->
                    val v = e.attribute("android:value") ?: return@forEach
                    if (v.endsWith("=false") && v.removeSuffix("=false") in FLAGS_ON) {
                        e.setAttribute("android:value", v.removeSuffix("=false") + "=true")
                    }
                }
                val rows = screen.children.toList()
                fun row(k: String) = rows.singleOrNull { key(it.attribute("android:key")) == k }
                val useVoice = row("enable_voice_input")?.attribute("android:key")
                val advanced = row("enable_enhanced_voice_typing")?.attribute("android:key")
                    ?: throw PatchException("$path has no advanced features switch")
                fun category(id: String, title: String, keys: List<String>) =
                    screen.appendChild("androidx.preference.PreferenceCategory") {
                        setAttribute("android:key", id)
                        setAttribute("android:title", title)
                    }.also { category ->
                        keys.mapNotNull(::row).forEach {
                            category.appendCopy(it)
                            it.remove()
                        }
                    }
                // Gboard's own rows first, then its own flag switches for what the patch turns on.
                category(
                    "mp_cat_advanced", "Advanced voice typing",
                    listOf(
                        "enable_enhanced_voice_typing", "enable_enhanced_voice_typing_auto_punctuation",
                        "enable_enhanced_voice_typing_automatic_language_switching", "show_agsa_voice_settings",
                    ),
                ).apply {
                    fun flagSwitch(flag: String, title: String, summary: String) =
                        appendChild("com.google.android.apps.inputmethod.latin.preference.OverrideFlagPreference") {
                            setAttribute("android:persistent", "false")
                            setAttribute("android:key", "$flag=true")
                            setAttribute("android:title", title)
                            setAttribute("android:summary", summary)
                            setAttribute("android:dependency", advanced)
                        }
                    flagSwitch("enable_nga_data_share", "Learn from corrections", "Remember words you fix by hand, on this device only")
                    flagSwitch("enable_punctuation_spacing_normalization", "Tidy spacing", "Fix spaces around punctuation")
                }
                category(
                    "mp_cat_mic", "Microphone",
                    listOf("use_bluetooth_mic", "enable_global_direct_to_dictation", "show_emoji_button_on_toolbar"),
                ).apply {
                    fun switch(k: String, title: String, summary: String, on: Boolean) = appendChild("SwitchPreferenceCompat") {
                        if (useVoice != null) setAttribute("android:dependency", useVoice)
                        setAttribute("android:persistent", "true")
                        setAttribute("android:key", k)
                        setAttribute("android:defaultValue", on.toString())
                        setAttribute("android:title", title)
                        setAttribute("android:summary", summary)
                    }
                    switch("mp_voice_no_audio_focus", "Keep other audio playing", "Don't pause or lower music and videos", false)
                    switch("mp_voice_incognito", "Voice typing in incognito", "Show the mic in private and incognito fields", true)
                }
                screen.appendChild("androidx.preference.PreferenceCategory") {
                    setAttribute("android:key", "mp_cat_help")
                    setAttribute("android:title", "Troubleshooting")
                }.appendChild("Preference") {
                    setAttribute("android:key", "mp_voice_log")
                    setAttribute("android:persistent", "false")
                    setAttribute("android:title", "Copy voice typing log")
                    setAttribute("android:summary", "Gboard's own log lines, never what you said")
                    appendChild("intent") {
                        setAttribute("android:targetPackage", packageName)
                        setAttribute("android:targetClass", LOG_ACTIVITY)
                    }
                }
            }
        }
    }
}

/** Direct AudioManager.requestAudioFocus / abandonAudioFocusRequest(AudioFocusRequest) calls. */
private fun focusCall(insn: Instruction): String? {
    if (insn.opcode != Opcode.INVOKE_VIRTUAL) return null
    val ref = insn.method() ?: return null
    if (ref.definingClass != "Landroid/media/AudioManager;" || ref.returnType != "I") return null
    if (ref.parameterTypes.map(CharSequence::toString) != listOf("Landroid/media/AudioFocusRequest;")) return null
    return when (ref.name) {
        "requestAudioFocus" -> "request"
        "abandonAudioFocusRequest" -> "abandon"
        else -> null
    }
}

/**
 * Gboard hides the mic and refuses dictation in incognito. Both places see the session as not
 * incognito when the "Voice typing in incognito" switch is on.
 */
private fun allowIncognitoVoice(methodsWithString: (String) -> List<Pair<ClassDef, Method>>) {
    val context = "Landroid/content/Context;"
    val editorInfo = "Landroid/view/inputmethod/EditorInfo;"
    // 1) Mic key: the only static (Context, EditorInfo, boolean incognito) check that makes two
    //    field-type checks and branches on its boolean.
    val candidates = mutableListOf<Pair<ClassDef, Method>>()
    classDefForEach { cd ->
        cd.methods.forEach { m ->
            if (!AccessFlags.STATIC.isSet(m.accessFlags) || m.returnType != "Z" ||
                m.params() != listOf(context, editorInfo, "Z")
            ) return@forEach
            val insns = m.implementation?.instructions?.toList() ?: return@forEach
            if (insns.any { it.opcode == Opcode.CONST_STRING }) return@forEach
            val typeChecks = insns.count { i ->
                i.opcode == Opcode.INVOKE_STATIC && i.method()!!.let {
                    it.returnType == "Z" && it.parameterTypes.map(CharSequence::toString) == listOf(editorInfo)
                }
            }
            val reg = m.implementation!!.registerCount - 1
            val branches = insns.any { i ->
                (i.opcode == Opcode.IF_EQZ || i.opcode == Opcode.IF_NEZ) && (i as OneRegisterInstruction).registerA == reg
            }
            if (typeChecks >= 2 && branches) candidates += cd to m
        }
    }
    if (candidates.size != 1) throw PatchException("Mic availability check not found (${candidates.size})")
    val (checkCd, check) = candidates.single()
    mutableClassDefBy(checkCd).methods.first {
        it.name == check.name && it.params() == check.params() && it.returnType == check.returnType
    }.apply {
        val reg = implementation!!.registerCount - 1
        if (reg > 15) throw PatchException("Unexpected mic availability check")
        addInstructions(0, "invoke-static {v$reg}, $INCOGNITO_EXT->filter(Z)Z\nmove-result v$reg")
    }

    // 2) Dictation: the session's incognito flag, read right before this log line.
    val log = "Dictation is not enabled in incognito mode input session. workprofile=%s [SD]"
    val sites = methodsWithString(log)
    if (sites.isEmpty()) throw PatchException("Dictation incognito check not found")
    val insns = sites[0].second.implementation!!.instructions.toList()
    val logIndex = insns.indexOfFirst { it.string() == log }
    val flag = (0 until logIndex - 1).firstNotNullOfOrNull { i ->
        val a = insns[i]
        val b = insns[i + 1]
        if (a.opcode == Opcode.IGET_BOOLEAN && b.opcode == Opcode.IF_NEZ &&
            (a as TwoRegisterInstruction).registerA == (b as OneRegisterInstruction).registerA
        ) a.field() else null
    } ?: throw PatchException("Dictation incognito flag not found")
    val writers = mutableListOf<ClassDef>()
    classDefForEach { cd ->
        if (cd.methods.any { m ->
                m.implementation?.instructions?.any { i ->
                    i.opcode == Opcode.IPUT_BOOLEAN && i.field()!!.let { it.definingClass == flag.definingClass && it.name == flag.name }
                } == true
            }
        ) writers += cd
    }
    var writes = 0
    writers.forEach { cd ->
        mutableClassDefBy(cd).methods.forEach { m ->
            val l = m.implementation?.instructions?.toList() ?: return@forEach
            l.indices.filter { i ->
                l[i].opcode == Opcode.IPUT_BOOLEAN && l[i].field()!!.let { it.definingClass == flag.definingClass && it.name == flag.name }
            }.sortedDescending().forEach { i ->
                val reg = (l[i] as TwoRegisterInstruction).registerA
                if (reg > 15) throw PatchException("Unexpected incognito flag register")
                m.insertInPath(i, "invoke-static {v$reg}, $INCOGNITO_EXT->filter(Z)Z\nmove-result v$reg")
                writes++
            }
        }
    }
    if (writes == 0) throw PatchException("Dictation incognito flag write not found")
}
