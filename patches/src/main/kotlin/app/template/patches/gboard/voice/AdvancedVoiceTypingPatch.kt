/*
 * Approach (which flags turn on Gboard's consolidated "smart dictation" stack, and the
 * com.google.android.tts package query) follows Gboard-patches by jasonwu1994 (GPLv3):
 * https://github.com/jasonwu1994/Gboard-patches
 * Rewritten for Gboard 18.6.x, with the speech provider pinned to on-device recognition.
 */
package app.template.patches.gboard.voice

import app.morphe.patcher.Fingerprint
import app.morphe.patcher.extensions.InstructionExtensions.addInstructions
import app.morphe.patcher.extensions.InstructionExtensions.addInstructionsWithLabels
import app.morphe.patcher.extensions.InstructionExtensions.getInstruction
import com.android.tools.smali.dexlib2.AccessFlags
import app.morphe.patcher.extensions.InstructionExtensions.replaceInstruction
import app.morphe.patcher.patch.PatchException
import app.morphe.patcher.patch.classDefByOrNull
import app.morphe.patcher.patch.classDefForEach
import app.morphe.patcher.patch.mutableClassDefBy
import app.morphe.patcher.patch.patch
import app.morphe.patcher.patch.resourceXml
import app.morphe.patcher.patch.resourceFile
import app.morphe.patcher.patch.packageMetadata
import com.android.tools.smali.dexlib2.Opcode
import com.android.tools.smali.dexlib2.iface.ClassDef
import com.android.tools.smali.dexlib2.iface.instruction.FiveRegisterInstruction
import com.android.tools.smali.dexlib2.iface.instruction.Instruction
import com.android.tools.smali.dexlib2.iface.instruction.OneRegisterInstruction
import com.android.tools.smali.dexlib2.iface.instruction.TwoRegisterInstruction
import com.android.tools.smali.dexlib2.iface.instruction.ReferenceInstruction
import com.android.tools.smali.dexlib2.iface.instruction.RegisterRangeInstruction
import com.android.tools.smali.dexlib2.iface.reference.FieldReference
import com.android.tools.smali.dexlib2.iface.reference.MethodReference
import com.android.tools.smali.dexlib2.iface.reference.StringReference

private const val FLAGS_EXT = "Lapp/template/extension/gboard/AdvancedVoiceFlags;"

// Smart dictation (advanced voice typing) flag definitions.
internal object SmartDictationFlagsFingerprint : Fingerprint(
    name = "<clinit>",
    strings = listOf("handle_fallback_inside_sd_stack", "enable_s3_as_fallback_in_smart_dictation"),
)

// Assistant voice typing (NGA) flag definitions.
internal object NgaFlagsFingerprint : Fingerprint(
    name = "<clinit>",
    strings = listOf("enable_nga", "nga_mic_tap_handshake_timeout_ms"),
)

/**
 * Flag name -> replacement method in [FLAGS_EXT]; `required` flags must be found and read.
 * `nga` = defined with the Assistant voice typing flags instead of the smart dictation flags.
 */
private data class FlagOverride(
    val name: String,
    val replacement: String,
    val required: Boolean,
    val nga: Boolean = false,
)

private val FLAG_OVERRIDES = listOf(
    // Loads Gboard's Assistant voice typing module (rainbow mic, handleLaunchVoice). Without it the
    // mic always opens the legacy voice input.
    FlagOverride("enable_nga", "enabled", true, nga = true),
    // Mic button routes voice input through the smart dictation stack.
    FlagOverride("handle_fallback_inside_sd_stack", "enabled", true),
    // Advanced features: automatic punctuation/capitalization/emoji, voice commands. These run
    // formatter processors that load model files (punctuation_model.tflite, spoken_emojis_patterns
    // .binarypb, ...) which Gboard normally downloads via MDD. On a fused APK that download doesn't
    // run, so the files are fetched by the "Download advanced voice typing files" button in the patch
    // settings and served to the formatters through the Lsdx.c (getFileUri) hook below.
    FlagOverride("enable_advanced_features_in_consolidated_sd_stack", "enabled", true),
    // Install/load the dictation native split.
    FlagOverride("enable_dictation_feature_split_install", "enabled", false),
    // Keep it on-device: speech provider = Speech Services by Google, never Google's server (S3).
    FlagOverride("asr_provider", "onDeviceAsrProvider", true),
    FlagOverride("enable_s3_as_fallback_in_smart_dictation", "disabled", true),
    // Gboard's own fixes, off by default: tidy spaces around punctuation, no stray space before the
    // final punctuation mark.
    FlagOverride("enable_punctuation_spacing_normalization", "enabled", true),
    FlagOverride("strip_left_context_trailing_whitespace_for_last_punctuation", "enabled", true),
    // Faster lookups of alternative words (the underline suggestions).
    FlagOverride("use_trie_for_speech_alternatives", "enabled", true),
    // Fewer repeated "is the language pack there?" calls to Speech Services (quicker mic start).
    FlagOverride("cache_and_coalesce_sbg_availability_checks", "enabled", true),
    // Learning from corrections: when a dictated word is fixed by hand, Gboard's own engine works out the
    // correction and keeps it on the phone to recognize that word next time. "Data share" is the part
    // that watches for corrections; its only receiver is Gboard's local store.
    FlagOverride("enable_nga_data_share", "enabled", true, nga = true),
    // ... also when a message is sent, which clears the field before Gboard has looked at it.
    FlagOverride("enable_handle_input_context_reloaded", "enabled", true, nga = true),
)

private const val SPEECH_SERVICES_PACKAGE = "com.google.android.tts"
private const val SETUP_ACTIVITY = "app.template.extension.gboard.VoiceSetupActivity"
private const val DIAG_EXT = "Lapp/template/extension/gboard/VoiceDiagnostics;"
private object SpeechServicesAnchor

@Suppress("unused")
val advancedVoiceTypingPatch = patch(
    name = "Advanced voice typing",
    description = "Turns on Gboard's advanced voice typing (automatic punctuation, voice commands) using " +
        "on-device speech recognition from Speech Services by Google. Google's server recognizer is " +
        "never used as provider or fallback. Needs Speech Services by Google with its offline language " +
        "installed. Approach based on Gboard-patches (jasonwu1994).",
    default = true,
) {
    compatibleWith(COMPATIBILITY_GBOARD)
    extendWith("extensions/extension.mpe")

    execute {
        // --- Resolve each flag's static field from the flag definitions.
        val sdClinit = SmartDictationFlagsFingerprint.originalMethod.implementation!!.instructions.toList()
        val ngaClinit = NgaFlagsFingerprint.originalMethod.implementation!!.instructions.toList()
        fun Instruction.string() = ((this as? ReferenceInstruction)?.reference as? StringReference)?.string
        fun Instruction.method() = (this as? ReferenceInstruction)?.reference as? MethodReference
        fun Instruction.field() = (this as? ReferenceInstruction)?.reference as? FieldReference
        val fields = FLAG_OVERRIDES.mapNotNull { flag ->
            val clinit = if (flag.nga) ngaClinit else sdClinit
            val nameIndex = clinit.indexOfFirst { it.string() == flag.name }
            if (nameIndex < 0) {
                if (flag.required) throw PatchException("Flag ${flag.name} not found")
                return@mapNotNull null
            }
            // const-string name, default, invoke factory, move-result, sput-object field
            val field = (nameIndex + 1 until minOf(nameIndex + 8, clinit.size)).firstNotNullOfOrNull { i ->
                ((clinit[i] as? ReferenceInstruction)?.reference as? FieldReference)
                    ?.takeIf { clinit[i].opcode == Opcode.SPUT_OBJECT }
            } ?: throw PatchException("Field for flag ${flag.name} not found")
            flag to field
        }

        fun FieldReference.matches(other: FieldReference) =
            definingClass == other.definingClass && name == other.name && type == other.type

        // --- Replace every read of those flags' values.
        val hooks = mutableMapOf<String, Int>()
        val readers = mutableListOf<ClassDef>()
        classDefForEach { cd ->
            if (cd.methods.any { m ->
                    m.implementation?.instructions?.any { i ->
                        i.opcode == Opcode.SGET_OBJECT && fields.any { (_, f) ->
                            ((i as ReferenceInstruction).reference as FieldReference).matches(f)
                        }
                    } == true
                }
            ) readers += cd
        }
        readers.forEach { cd ->
            mutableClassDefBy(cd).methods.forEach { m ->
                val insns = m.implementation?.instructions?.toList() ?: return@forEach
                // index to insert after -> smali to insert
                val sites = mutableListOf<Pair<Int, String>>()
                insns.forEachIndexed { s, insn ->
                    if (insn.opcode != Opcode.SGET_OBJECT) return@forEachIndexed
                    val ref = (insn as ReferenceInstruction).reference as FieldReference
                    val (flag, field) = fields.firstOrNull { (_, f) -> ref.matches(f) } ?: return@forEachIndexed
                    val flagReg = (insn as OneRegisterInstruction).registerA
                    // flag.g() returns the current value: invoke-interface {vFlag}, ...->g()Ljava/lang/Object;
                    val call = (s + 1 until minOf(s + 7, insns.size)).firstOrNull { j ->
                        val c = insns[j]
                        val range = c.opcode == Opcode.INVOKE_INTERFACE_RANGE || c.opcode == Opcode.INVOKE_VIRTUAL_RANGE
                        (range || c.opcode == Opcode.INVOKE_INTERFACE || c.opcode == Opcode.INVOKE_VIRTUAL) &&
                            ((c as ReferenceInstruction).reference as MethodReference).let {
                                it.name == "g" && it.parameterTypes.isEmpty() && it.returnType == "Ljava/lang/Object;"
                            } && (if (range) (c as RegisterRangeInstruction).startRegister
                                else (c as FiveRegisterInstruction).registerC) == flagReg
                    }
                    if (call != null && call + 1 < insns.size && insns[call + 1].opcode == Opcode.MOVE_RESULT_OBJECT) {
                        val reg = (insns[call + 1] as OneRegisterInstruction).registerA
                        sites += (call + 1) to """
                            invoke-static {}, $FLAGS_EXT->${flag.replacement}()Ljava/lang/Object;
                            move-result-object v$reg
                        """
                        hooks[flag.name] = (hooks[flag.name] ?: 0) + 1
                    } else if (call == null && flag.replacement == "enabled") {
                        // The flag object is handed on and read later: hand on an always-on proxy instead.
                        sites += s to """
                            invoke-static/range {v$flagReg .. v$flagReg}, $FLAGS_EXT->forceEnabled(Ljava/lang/Object;)Ljava/lang/Object;
                            move-result-object v$flagReg
                            check-cast v$flagReg, ${field.type}
                        """
                        hooks[flag.name] = (hooks[flag.name] ?: 0) + 1
                    }
                }
                sites.sortedByDescending { it.first }.forEach { (after, smali) ->
                    m.addInstructions(after + 1, smali)
                }
            }
        }
        FLAG_OVERRIDES.filter { it.required }.forEach { flag ->
            if ((hooks[flag.name] ?: 0) == 0) throw PatchException("No reads of flag ${flag.name} found")
        }

        // --- Diagnostics: keep Gboard's own voice typing log lines for the Offline voice model screen.
        mutableClassDefBy(DIAG_EXT).methods.first { it.name == "patched" }.apply {
            addInstructions(0, "const/4 v0, 0x1\nreturn v0")
        }
        // Gboard's logger (Flogger): every t(String)/u(String, int)/... call ends in one private
        // method (String format, Object[] args) of the same class. Hook that method.
        var logHooks = 0
        val logClasses = mutableListOf<Pair<ClassDef, String>>() // class, central method name
        classDefForEach { cd ->
            val t = cd.methods.firstOrNull { m ->
                m.name == "t" && m.returnType == "V" && m.parameterTypes.map(CharSequence::toString) == listOf("Ljava/lang/String;")
            } ?: return@classDefForEach
            val central = t.implementation?.instructions?.firstNotNullOfOrNull { i ->
                ((i as? ReferenceInstruction)?.reference as? MethodReference)?.takeIf {
                    i.opcode == Opcode.INVOKE_DIRECT && it.definingClass == cd.type && it.returnType == "V" &&
                        it.parameterTypes.map(CharSequence::toString) == listOf("Ljava/lang/String;", "[Ljava/lang/Object;")
                }
            } ?: return@classDefForEach
            logClasses += cd to central.name
        }
        logClasses.forEach { (cd, name) ->
            mutableClassDefBy(cd).methods.filter { m ->
                m.name == name && m.parameterTypes.map(CharSequence::toString) == listOf("Ljava/lang/String;", "[Ljava/lang/Object;")
            }.forEach { m ->
                m.addInstructions(0, "invoke-static/range {p1 .. p2}, $DIAG_EXT->log(Ljava/lang/String;[Ljava/lang/Object;)V")
                logHooks++
            }
        }
        if (logHooks == 0) throw PatchException("Gboard logger not found")

        // ================= Never use Google's server (S3) or the system voice IME =================
        // Methods by the log strings they contain.
        fun methodsWithString(vararg strings: String): List<Pair<ClassDef, com.android.tools.smali.dexlib2.iface.Method>> {
            val found = mutableListOf<Pair<ClassDef, com.android.tools.smali.dexlib2.iface.Method>>()
            classDefForEach { cd ->
                cd.methods.forEach { m ->
                    val ss = m.implementation?.instructions?.mapNotNull { it.string() }?.toSet() ?: return@forEach
                    if (strings.all { it in ss }) found += cd to m
                }
            }
            return found
        }
        fun mutable(cd: ClassDef, m: com.android.tools.smali.dexlib2.iface.Method) =
            mutableClassDefBy(cd).methods.first {
                it.name == m.name && it.parameterTypes.map(CharSequence::toString) ==
                    m.parameterTypes.map(CharSequence::toString) && it.returnType == m.returnType
            }

        // 1) Fallback provider list: drop the "S3 is available" and "System Voice IME is available" adds.
        val listBuilders = methodsWithString("S3 is available. [SD]", "System Voice IME is available. [SD]")
        if (listBuilders.size != 1) throw PatchException("Fallback provider list builder not found")
        var s3Field: FieldReference? = null
        mutable(listBuilders[0].first, listBuilders[0].second).apply {
            val insns = implementation!!.instructions.toList()
            listOf("S3 is available. [SD]", "System Voice IME is available. [SD]").map { log ->
                val logIndex = insns.indexOfFirst { it.string() == log }
                val add = (logIndex until minOf(logIndex + 8, insns.size)).firstOrNull { j ->
                    insns[j].opcode == Opcode.INVOKE_INTERFACE &&
                        ((insns[j] as ReferenceInstruction).reference as MethodReference).let {
                            it.definingClass == "Ljava/util/List;" && it.name == "add"
                        }
                } ?: throw PatchException("Provider add after '$log' not found")
                if (insns[add + 1].opcode == Opcode.MOVE_RESULT) throw PatchException("Unexpected provider add shape")
                if (log.startsWith("S3")) {
                    s3Field = (logIndex until add).firstNotNullOfOrNull { j ->
                        ((insns[j] as? ReferenceInstruction)?.reference as? FieldReference)
                            ?.takeIf { insns[j].opcode == Opcode.SGET_OBJECT }
                    }
                }
                add
            }.sortedDescending().forEach { add -> replaceInstruction(add, "nop") }
        }
        val s3 = s3Field ?: throw PatchException("S3 provider constant not found")

        // 2) Provider selection: when Speech Services can't serve the language, choose no provider
        //    (Gboard then uses its regular offline voice input) instead of S3.
        val selectors = methodsWithString("SBG path failed. Reason: %s. Trying S3 path. [SD]")
        if (selectors.isEmpty()) throw PatchException("ASR provider selector not found")
        selectors.forEach { (cd, m) ->
            mutable(cd, m).apply {
                val insns = implementation!!.instructions.toList()
                val logIndex = insns.indexOfFirst { it.string() == "SBG path failed. Reason: %s. Trying S3 path. [SD]" }
                val s3Read = (logIndex until insns.size).firstOrNull { j ->
                    insns[j].opcode == Opcode.SGET_OBJECT &&
                        ((insns[j] as ReferenceInstruction).reference as FieldReference).let {
                            it.definingClass == s3.definingClass && it.name == s3.name
                        }
                } ?: throw PatchException("S3 selection not found")
                // The other branch reads the "none" provider constant of the same enum.
                val none = (s3Read + 1 until minOf(s3Read + 6, insns.size)).firstNotNullOfOrNull { j ->
                    ((insns[j] as? ReferenceInstruction)?.reference as? FieldReference)?.takeIf {
                        insns[j].opcode == Opcode.SGET_OBJECT && it.definingClass == s3.definingClass && it.name != s3.name
                    }
                } ?: throw PatchException("'No provider' constant not found")
                val reg = (insns[s3Read] as OneRegisterInstruction).registerA
                replaceInstruction(s3Read, "sget-object v$reg, ${none.definingClass}->${none.name}:${none.type}")
            }
        }

        // 3) Last line of defence: the S3 (server) recognizer client never connects or sends audio.
        // The S3 client class is the one whose toString-like method builds "S3AsrClient, id = ".
        val s3ClientTypes = methodsWithString("S3AsrClient, id = ").map { it.first.type }.toSet()
        if (s3ClientTypes.size != 1) throw PatchException("S3 client class not found (${s3ClientTypes.size})")
        var s3Guards = 0
        listOf("#start [SD]", "#processAudio bytes=%d [SD]").forEach { log ->
            val targets = methodsWithString(log).filter { (cd, m) -> cd.type in s3ClientTypes && m.returnType == "V" }
            if (targets.isEmpty()) throw PatchException("S3 client method for '$log' not found")
            targets.forEach { (cd, m) ->
                mutable(cd, m).addInstructions(0, "return-void")
                s3Guards++
            }
        }

        // 4) Speech Services offers English offline as en-US: use it for every English variant
        //    (otherwise en-CA, en-GB, ... are "not supported" and Gboard looked for another provider).
        var localeHooks = 0
        classDefForEach { cd ->
            val isSbgConfig = cd.methods.any { m ->
                m.name == "toString" && m.implementation?.instructions?.any {
                    it.string()?.startsWith("SbgAsrConfig: {initialLocale: ") == true
                } == true
            }
            if (!isSbgConfig) return@classDefForEach
            mutableClassDefBy(cd).methods.filter { it.name == "<init>" }.forEach { ctor ->
                val params = ctor.parameterTypes.map(CharSequence::toString)
                val idx = params.indexOf("Ljava/util/Locale;")
                if (idx < 0) return@forEach
                // p0 = this; parameters before the Locale are all single-width objects here.
                if (params.take(idx).any { it == "J" || it == "D" }) throw PatchException("Unexpected SbG config ctor")
                val p = "p${idx + 1}"
                ctor.addInstructions(
                    0,
                    """
                        invoke-static {$p}, $FLAGS_EXT->sbgLocale(Ljava/util/Locale;)Ljava/util/Locale;
                        move-result-object $p
                    """,
                )
                localeHooks++
            }
        }
        if (localeHooks == 0) throw PatchException("SbG config constructor not found")

        // 5) Gboard only offers voice typing when Speech Services' offline model has SPOKEN_PUNCTUATION and
        //    OFFENSIVE_WORD_MASKING; the downloadable English pack lacks them, so the answer is "language
        //    not supported" (eligibility 50). The recognition request itself doesn't use this set by
        //    default, and Gboard's own files handle punctuation, so only the availability check changes.
        // 5a) The class holding that feature set.
        val featureNames = listOf("FEATURE_SPOKEN_PUNCTUATION", "FEATURE_OFFENSIVE_WORD_MASKING")
        val enumDef = methodsWithString(*featureNames.toTypedArray(), "FEATURE_LANG_ID")
            .singleOrNull { it.second.name == "<clinit>" }?.first ?: throw PatchException("Speech feature enum not found")
        fun enumField(constName: String): FieldReference {
            val insns = enumDef.methods.first { it.name == "<clinit>" }.implementation!!.instructions.toList()
            val s = insns.indexOfFirst { it.string() == constName }
            val init = (s until insns.size).first { j ->
                insns[j].opcode == Opcode.INVOKE_DIRECT &&
                    ((insns[j] as ReferenceInstruction).reference as MethodReference).name == "<init>"
            }
            val objReg = (insns[init] as FiveRegisterInstruction).registerC
            val put = (init until insns.size).first { j ->
                insns[j].opcode == Opcode.SPUT_OBJECT && (insns[j] as OneRegisterInstruction).registerA == objReg
            }
            return (insns[put] as ReferenceInstruction).reference as FieldReference
        }
        val pixelOnly = featureNames.map(::enumField)
        val featureSets = mutableListOf<String>()
        classDefForEach { cd ->
            val insns = cd.methods.firstOrNull { it.name == "<clinit>" }?.implementation?.instructions?.toList()
                ?: return@classDefForEach
            if (insns.size != 6) return@classDefForEach
            val reads = insns.filter { it.opcode == Opcode.SGET_OBJECT }.map { it.field()!! }
            if (reads.size != 2 || !pixelOnly.all { p -> reads.any { it.matches(p) } }) return@classDefForEach
            featureSets += insns.first { it.opcode == Opcode.SPUT_OBJECT }.field()!!.definingClass
        }
        val swsField = featureSets.singleOrNull()
            ?: throw PatchException("Required speech feature set not found (${featureSets.size})")

        // 5b) The SbG model-availability request (the builder that reads the feature set AND references
        //     the Luyg availability-request proto) must NOT require these features, or Speech Services
        //     answers "language not supported" (eligibility 50). Overwrite the loaded set with an empty
        //     ImmutableSet so the availability request asks for no required features. The recognition
        //     builders (which reference Luyd/Luzd, not Luyg) keep the real feature set.
        var availPatched = 0
        classDefForEach { cd ->
            cd.methods.forEach { m ->
                val insns = m.implementation?.instructions?.toList() ?: return@forEach
                val swsRead = insns.indexOfFirst {
                    it.opcode == Opcode.SGET_OBJECT &&
                        ((it as ReferenceInstruction).reference as? FieldReference)
                            ?.let { f -> f.definingClass == swsField && f.name == "a" } == true
                }
                if (swsRead < 0) return@forEach
                val refsAvailReq = insns.any {
                    ((it as? ReferenceInstruction)?.reference as? FieldReference)?.definingClass == "Luyg;"
                }
                if (!refsAvailReq) return@forEach
                val reg = (insns[swsRead] as OneRegisterInstruction).registerA
                val setType = ((insns[swsRead] as ReferenceInstruction).reference as FieldReference).type
                // ImmutableSet.copyOf(Collection) -- the set type's only STATIC (Collection) -> set factory.
                val copyOf = classDefByOrNull(setType)?.methods?.filter { cm ->
                    AccessFlags.STATIC.isSet(cm.accessFlags) && cm.returnType == setType &&
                        cm.parameterTypes.map(CharSequence::toString) == listOf("Ljava/util/Collection;")
                }?.singleOrNull() ?: throw PatchException("Set factory not found for $setType")
                mutable(cd, m).addInstructions(
                    swsRead + 1,
                    """
                        invoke-static {}, Ljava/util/Collections;->emptyList()Ljava/util/List;
                        move-result-object v$reg
                        invoke-static {v$reg}, $setType->${copyOf.name}(Ljava/util/Collection;)$setType
                        move-result-object v$reg
                    """,
                )
                availPatched++
            }
        }
        if (availPatched != 1) throw PatchException("SbG availability request builder not found ($availPatched)")

        // 6) Native dictation split. The eligibility check calls NativeLibHelper to load Gboard's own
        //    libdictation_jni.so (the in-process SODA recognizer). That library ships only in the
        //    dictation feature split, which a Morphe-fused base APK doesn't carry, so the check fails
        //    with NON_ELIGIBLE_NATIVE_SPLIT_UNAVAILABLE (code 51). With the speech provider pinned to
        //    Speech Services (SBG), recognition runs in that app and Gboard never calls its own SODA
        //    library, so the readiness query can safely report it as loaded.
        val nativeGateLog = "Dictation is not enabled because native split is not loaded. [SD]"
        val nativeGate = methodsWithString(nativeGateLog)
        if (nativeGate.size != 1) throw PatchException("Native split gate not found (${nativeGate.size})")
        val ngInsns = nativeGate[0].second.implementation!!.instructions.toList()
        val ngStr = ngInsns.indexOfFirst { it.string() == nativeGateLog }
        // The readiness query is the last no-arg static ()Z invoked before the "not loaded" log.
        val nativeCheck = (ngStr - 1 downTo 0).firstNotNullOfOrNull { i ->
            val ins = ngInsns[i]
            if (ins.opcode == Opcode.INVOKE_STATIC) {
                val r = (ins as ReferenceInstruction).reference as MethodReference
                if (r.returnType == "Z" && r.parameterTypes.isEmpty()) r else null
            } else null
        } ?: throw PatchException("Native split readiness check not found")
        val nativeCheckClass = classDefByOrNull(nativeCheck.definingClass)
            ?: throw PatchException("Native split readiness class missing")
        val nativeCheckMethod = nativeCheckClass.methods.firstOrNull {
            it.name == nativeCheck.name && it.returnType == "Z" && it.parameterTypes.isEmpty() &&
                AccessFlags.STATIC.isSet(it.accessFlags)
        } ?: throw PatchException("Native split readiness method missing")
        // Gboard's own loader is skipped by this, so load libdictation_jni (formatter + emoji NLU
        // natives, also used with SBG) ourselves.
        mutable(nativeCheckClass, nativeCheckMethod).addInstructions(
            0,
            """
                invoke-static {}, Lapp/template/extension/gboard/DictationJni;->ensure()Z
                const/4 v0, 0x1
                return v0
            """,
        )

        // ================= Formatter files bundled in the APK (no download) =================
        val dataExt = "Lapp/template/extension/gboard/SmartDictationData;"
        // a) Availability check: a file missing from Gboard's download manager counts as available
        //    when a manually downloaded copy exists (then the check moves on to the next file).
        val availability = methodsWithString("File is not available, fileId: %s [SD]")
        if (availability.size != 1) throw PatchException("Data file availability check not found")
        mutable(availability[0].first, availability[0].second).apply {
            val insns = implementation!!.instructions.toList()
            val logStr = insns.indexOfFirst { it.string() == "File is not available, fileId: %s [SD]" }
            // Loop over the required files: head = first Iterator.hasNext() after the list is fetched.
            val listCall = insns.indexOfFirst { i ->
                i.opcode == Opcode.INVOKE_STATIC && ((i as ReferenceInstruction).reference as MethodReference).let {
                    it.returnType == "Ljava/util/List;" && it.parameterTypes.map(CharSequence::toString) == listOf("Ljava/util/Locale;")
                }
            }
            if (listCall < 0 || listCall > logStr) throw PatchException("Required data file list not found")
            val loopHead = (listCall until logStr).firstOrNull { j ->
                insns[j].opcode == Opcode.INVOKE_INTERFACE &&
                    ((insns[j] as ReferenceInstruction).reference as MethodReference).name == "hasNext"
            } ?: throw PatchException("Data file loop not found")
            // Loop body start: next() -> move-result -> check-cast -> iget-object fileId (String).
            val fileIdRead = (loopHead until logStr).firstOrNull { j ->
                insns[j].opcode == Opcode.IGET_OBJECT &&
                    ((insns[j] as ReferenceInstruction).reference as FieldReference).type == "Ljava/lang/String;"
            } ?: throw PatchException("Data file id read not found")
            val fileIdReg = (insns[fileIdRead] as TwoRegisterInstruction).registerA
            // Scratch register: the one the very next call's move-result overwrites (so it's dead here).
            val nextMoveResult = (fileIdRead + 1 until minOf(fileIdRead + 4, logStr)).firstOrNull { j ->
                insns[j].opcode == Opcode.MOVE_RESULT
            } ?: throw PatchException("Unexpected data file loop shape")
            val scratch = (insns[nextMoveResult] as OneRegisterInstruction).registerA
            if (scratch == fileIdReg || (fileIdRead + 1 until nextMoveResult).any { j ->
                    // the scratch register must not be read before that move-result
                    (insns[j] as? FiveRegisterInstruction)?.let { f ->
                        listOf(f.registerC, f.registerD, f.registerE, f.registerF, f.registerG).take(f.registerCount).contains(scratch)
                    } == true
                }
            ) throw PatchException("No safe scratch register in data file loop")
            // Every register is exactly as on a normal loop iteration here, so jumping to the
            // loop head ("next file") is safe.
            addInstructionsWithLabels(
                fileIdRead + 1,
                """
                    invoke-static/range {v$fileIdReg .. v$fileIdReg}, $dataExt->manualFileAvailable(Ljava/lang/String;)Z
                    move-result v$scratch
                    if-nez v$scratch, :mpnextfile
                """,
                app.morphe.patcher.util.smali.ExternalLabel("mpnextfile", getInstruction(loopHead)),
            )
        }

        // b) File lookup: return the manually downloaded copy when there is one.
        val lookups = methodsWithString("Model doesn't exist for ", "getFileUri(...)")
        if (lookups.isEmpty()) throw PatchException("Data file lookup not found")
        lookups.forEach { (cd, m) ->
            val params = m.parameterTypes.map(CharSequence::toString)
            if (params.size != 3 || params[0] != "Ljava/util/Locale;" || params[1] != "Ljava/lang/String;" ||
                AccessFlags.STATIC.isSet(m.accessFlags)
            ) throw PatchException("Unexpected data file lookup signature")
            mutable(cd, m).apply {
                if ((implementation!!.registerCount - 4) < 1) throw PatchException("No free register in data file lookup")
                addInstructionsWithLabels(
                    0,
                    """
                        invoke-static/range {p1 .. p2}, $dataExt->manualFileUri(Ljava/util/Locale;Ljava/lang/String;)Landroid/net/Uri;
                        move-result-object v0
                        if-eqz v0, :mporiginal
                        return-object v0
                    """,
                    app.morphe.patcher.util.smali.ExternalLabel("mporiginal", getInstruction(0)),
                )
            }
        }

        // c) Put the files in the APK (assets/mp_sd/en/...); the extension copies them to files/ on first
        //    use. They're Google's, so public builds don't carry them: they are fetched from Google's own
        //    download location while patching. Gboard itself never has to go online for them.
        FORMATTER_FILE_HASHES.keys.forEach { name ->
            val out = resourceFile("assets/mp_sd/en/$name")
            out.parentFile.mkdirs()
            val bundled = SpeechServicesAnchor::class.java.classLoader.getResourceAsStream("gboard/sd/en/$name")
            if (bundled != null) bundled.use { i -> out.outputStream().use { o -> i.copyTo(o) } }
            else downloadGoogleFile("$FORMATTER_FILES$name", FORMATTER_FILE_HASHES.getValue(name), out)
        }

        // --- Learning from corrections. Gboard compares how words sound, with a small pronunciation file
        //     it normally downloads; it's added while patching like the files above.
        val learnExt = "Lapp/template/extension/gboard/VoiceLearning;"
        resourceFile("assets/mp_g2p/en-US.zip").let { out ->
            out.parentFile.mkdirs()
            val bundled = SpeechServicesAnchor::class.java.classLoader.getResourceAsStream("gboard/g2p/en-US.zip")
            if (bundled != null) bundled.use { i -> out.outputStream().use { o -> i.copyTo(o) } }
            else downloadGoogleFile(PRONUNCIATION_FILE, PRONUNCIATION_FILE_HASH, out)
        }
        val learnSites = methodsWithString("maybeInit", "DataShare disabled by flag. [SDG]")
        if (learnSites.size != 1) throw PatchException("Correction learning not found (${learnSites.size})")
        val (learnCd, learnStart) = learnSites[0]
        // Nothing is learned in incognito: Gboard's own "is the keyboard incognito" check (static, reads
        // the field its dump loads right before printing "incognitoMode = ").
        val incognitoDumps = methodsWithString("incognitoMode = ")
        if (incognitoDumps.size != 1) throw PatchException("Incognito state not found (${incognitoDumps.size})")
        val incognitoField = incognitoDumps[0].second.implementation!!.instructions.toList().let { l ->
            l.take(l.indexOfFirst { it.string() == "incognitoMode = " }).last {
                it.opcode == Opcode.IGET_BOOLEAN && it.field()!!.definingClass == incognitoDumps[0].first.type
            }.field()!!
        }
        val isIncognito = incognitoDumps[0].first.methods.singleOrNull { m ->
            AccessFlags.STATIC.isSet(m.accessFlags) && m.returnType == "Z" && m.parameterTypes.isEmpty() &&
                m.implementation?.instructions?.any {
                    it.opcode == Opcode.IGET_BOOLEAN && it.field()!!.matches(incognitoField)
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
                    if-eqz v0, :mplearn
                    return-void
                """,
                app.morphe.patcher.util.smali.ExternalLabel("mplearn", getInstruction(0)),
            )
        }
        // Folder of the pronunciation file for a language tag.
        val soundLookup = learnCd.methods.singleOrNull {
            !AccessFlags.STATIC.isSet(it.accessFlags) && it.returnType == "Ljava/lang/String;" &&
                it.parameterTypes.map(CharSequence::toString) == listOf("Ljava/lang/String;")
        } ?: throw PatchException("Pronunciation file lookup not found")
        mutable(learnCd, soundLookup).apply {
            if (implementation!!.registerCount < 3) throw PatchException("No free register in pronunciation file lookup")
            addInstructionsWithLabels(
                0,
                """
                    invoke-static {p1}, $learnExt->soundsFolder(Ljava/lang/String;)Ljava/lang/String;
                    move-result-object v0
                    if-eqz v0, :mpsounds
                    return-object v0
                """,
                app.morphe.patcher.util.smali.ExternalLabel("mpsounds", getInstruction(0)),
            )
        }

        // --- "Advanced voice typing" screen (setup, English download with progress, test field),
        //     opened from Gboard's Voice typing settings.
        resourceXml("AndroidManifest.xml").use { manifest ->
            manifest.elements("application").first().appendChild("activity") {
                setAttribute("android:name", SETUP_ACTIVITY)
                setAttribute("android:exported", "false")
                setAttribute("android:label", "Advanced voice typing")
                setAttribute("android:theme", "@android:style/Theme.DeviceDefault")
                setAttribute("android:configChanges", "orientation|screenSize|screenLayout|smallestScreenSize|uiMode")
            }
        }
        val packageName = packageMetadata.packageName
        var added = 0
        listOf("res/xml/setting_voice.xml", "res/xml/setting_traditional_voice.xml").forEach { path ->
            resourceXml(path).use { xml ->
                // Right under "Use voice typing" (and greyed out with it), like Gboard's own entries.
                val screen = xml.elements("PreferenceScreen").first()
                val useVoice = screen.children.indexOfFirst { it.tag.endsWith("ColoredBackgroundSwitchPreference") }
                val useVoiceKey = if (useVoice >= 0) screen.children[useVoice].attribute("android:key") else null
                screen.insertChild(useVoice + 1, "Preference") {
                    if (useVoiceKey != null) setAttribute("android:dependency", useVoiceKey)
                    setAttribute("android:key", "mp_avt_setup")
                    setAttribute("android:persistent", "false")
                    setAttribute("android:title", "Advanced voice typing")
                    setAttribute("android:summary", "Setup, English download and test")
                    appendChild("intent") {
                        setAttribute("android:targetPackage", packageName)
                        setAttribute("android:targetClass", SETUP_ACTIVITY)
                    }
                }
                added++
            }
        }
        if (added == 0) throw PatchException("Voice settings screens not found")

        // --- "Keep other audio playing": route Gboard's audio focus calls through AudioFocusGuard.
        hookGboardPrefs()
        var focusSites = 0
        classDefForEach { cd ->
            if (cd.type.startsWith("Lapp/template/extension/")) return@classDefForEach
            val hit = cd.methods.any { m -> m.implementation?.instructions?.any { focusCall(it) != null } == true }
            if (!hit) return@classDefForEach
            mutableClassDefBy(cd).methods.forEach { m ->
                val insns = m.implementation?.instructions?.toList() ?: return@forEach
                insns.withIndex().filter { focusCall(it.value) != null }.reversed().forEach { (i, insn) ->
                    val call = insn as FiveRegisterInstruction
                    val target = if (focusCall(insn) == "request") "request" else "abandon"
                    m.replaceInstruction(
                        i,
                        "invoke-static {v${call.registerC}, v${call.registerD}}, " +
                            "Lapp/template/extension/gboard/AudioFocusGuard;->$target(Landroid/media/AudioManager;Landroid/media/AudioFocusRequest;)I",
                    )
                    focusSites++
                }
            }
        }
        if (focusSites < 2) throw PatchException("Audio focus calls not found ($focusSites)")
        var focusPrefs = 0
        listOf("res/xml/setting_voice.xml", "res/xml/setting_traditional_voice.xml").forEach { path ->
            resourceXml(path).use { xml ->
                val screen = xml.elements("PreferenceScreen").first()
                val useVoiceKey = screen.children.firstOrNull { it.tag.endsWith("ColoredBackgroundSwitchPreference") }
                    ?.attribute("android:key")
                screen.appendChild("SwitchPreferenceCompat") {
                    if (useVoiceKey != null) setAttribute("android:dependency", useVoiceKey)
                    setAttribute("android:key", "mp_voice_no_audio_focus")
                    setAttribute("android:defaultValue", "false")
                    setAttribute("android:title", "Keep other audio playing")
                    setAttribute(
                        "android:summary",
                        "Voice typing won't pause or lower music and videos. The mic may pick them up.",
                    )
                }
                focusPrefs++
            }
        }
        if (focusPrefs == 0) throw PatchException("Voice settings screens not found")

        // --- "Punctuation from Speech Services" switch. On: add the formatting block to the recognition request
        //     (Gboard only does so when its advanced features are off). The request builder reads the
        //     long dictation tag from its config, then "if (context.basicMode) add formatting block".
        val punctExt = "Lapp/template/extension/gboard/SpeechPunctuation;"
        val builders = methodsWithString("getStartActionRequest", "ENHANCED_VOICE_DICTATION")
        if (builders.size != 1) throw PatchException("Recognition request builder not found (${builders.size})")
        builders.forEach { (cd, m) ->
            val insns = m.implementation!!.instructions.toList()
            val blockSites = insns.indices.filter { i ->
                if (i + 5 >= insns.size || insns[i].opcode != Opcode.IGET_BOOLEAN ||
                    insns[i + 1].opcode != Opcode.IF_EQZ || insns[i + 2].opcode != Opcode.SGET_OBJECT
                ) return@filter false
                // The block's message type: exactly two switches ("on" + "hide trailing draft punctuation").
                val type = ((insns[i + 2] as ReferenceInstruction).reference as FieldReference).type
                val def = classDefByOrNull(type) ?: return@filter false
                val inst = def.fields.filter { !AccessFlags.STATIC.isSet(it.accessFlags) }.map { it.type }
                inst.sorted() == listOf("I", "Z", "Z")
            }
            if (blockSites.size != 1) throw PatchException("Formatting block not found (${blockSites.size})")
            val site = blockSites[0]
            val r = (insns[site] as TwoRegisterInstruction).registerA
            if (r > 15) throw PatchException("Formatting block register too high")
            mutable(cd, m).addInstructions(
                site + 1,
                """
                    invoke-static {v$r}, $punctExt->request(Z)Z
                    move-result v$r
                """,
            )
        }

        // --- ... and clear the "auto punctuation" option Gboard passes
        //     to its own formatter (the option it clears itself when Auto-punctuation is off).
        val nfi = classDefByOrNull("Lcom/google/android/libraries/inputmethod/voice/smartdictation/service/formatter/NativeFormatterImpl;")
            ?: throw PatchException("NativeFormatterImpl not found")
        val fmtCall = nfi.methods.single { m ->
            m.name == "a" && m.parameterTypes.size == 2 && !AccessFlags.STATIC.isSet(m.accessFlags)
        }
        val reqType = fmtCall.parameterTypes[0].toString()
        val optType = fmtCall.parameterTypes[1].toString()
        val autoPunct = classDefByOrNull(optType)?.fields?.singleOrNull { it.name == "d" && it.type == "Z" }
            ?: throw PatchException("Formatter auto-punctuation option not found")
        var punctSites = 0
        methodsWithString("InteractiveFormatter.java").forEach { (cd, m) ->
            val insns = m.implementation!!.instructions.toList()
            val call = insns.indexOfFirst { i ->
                i.opcode == Opcode.INVOKE_INTERFACE && ((i as ReferenceInstruction).reference as MethodReference)
                    .parameterTypes.map(CharSequence::toString) == listOf(reqType, optType)
            }
            if (call < 1) return@forEach
            val inv = insns[call] as FiveRegisterInstruction
            // The instruction before the call loads a value that is never used; its register is free.
            val prev = insns[call - 1]
            if (prev.opcode != Opcode.IGET_OBJECT) throw PatchException("Unexpected formatter call shape")
            val tmp = (prev as TwoRegisterInstruction).registerA
            if (tmp in listOf(inv.registerC, inv.registerD, inv.registerE)) throw PatchException("No scratch register for formatter options")
            val mm = mutable(cd, m)
            val callInsn = mm.getInstruction(call)
            mm.addInstructionsWithLabels(
                call,
                """
                    invoke-static {}, $punctExt->on()Z
                    move-result v$tmp
                    if-eqz v$tmp, :mpfmtcall
                    const/4 v$tmp, 0x0
                    iput-boolean v$tmp, v${inv.registerE}, $optType->${autoPunct.name}:Z
                """,
                app.morphe.patcher.util.smali.ExternalLabel("mpfmtcall", callInsn),
            )
            punctSites++
        }
        if (punctSites != 1) throw PatchException("Formatter options call not found ($punctSites)")

        // --- Voice commands and spoken emoji are looked up by exact phrase, so "Clear all." isn't "clear
        //     all". Gboard strips punctuation for that lookup only when it expects Speech Services to
        //     punctuate (speech enhancement); with the switch on it does. The typed text is not affected.
        val stripSites = methodsWithString("[,.!?]")
        if (stripSites.size != 1) throw PatchException("Command text cleanup not found (${stripSites.size})")
        stripSites.forEach { (cd, m) ->
            val insns = m.implementation!!.instructions.toList()
            val at = insns.indexOfFirst { it.string() == "[,.!?]" }
            if (at < 3 || insns[at - 1].opcode != Opcode.IF_EQZ || insns[at - 2].opcode != Opcode.MOVE_RESULT ||
                insns[at - 3].method()?.returnType != "Z"
            ) throw PatchException("Command text cleanup has an unexpected shape")
            val r = (insns[at - 1] as OneRegisterInstruction).registerA
            if (r > 15) throw PatchException("Command text cleanup register too high")
            mutable(cd, m).addInstructions(
                at - 1,
                """
                    invoke-static {v$r}, $punctExt->strip(Z)Z
                    move-result v$r
                """,
            )
        }

        listOf("res/xml/setting_voice.xml", "res/xml/setting_traditional_voice.xml").forEach { path ->
            resourceXml(path).use { xml ->
                val screen = xml.elements("PreferenceScreen").first()
                val useVoiceKey = screen.children.firstOrNull { it.tag.endsWith("ColoredBackgroundSwitchPreference") }
                    ?.attribute("android:key")
                screen.appendChild("SwitchPreferenceCompat") {
                    if (useVoiceKey != null) setAttribute("android:dependency", useVoiceKey)
                    setAttribute("android:key", "mp_voice_speech_punctuation")
                    setAttribute("android:defaultValue", "false")
                    setAttribute("android:title", "Punctuation from Speech Services")
                    setAttribute("android:summary", "Turn off to use Gboard's own punctuation.")
                }
            }
        }

        // --- Project link at the top of Settings > About.
        resourceXml("res/xml/setting_about.xml").use { xml ->
            xml.elements("PreferenceScreen").first().insertChild(0, "Preference") {
                setAttribute("android:key", "mp_about_project")
                setAttribute("android:persistent", "false")
                setAttribute("android:title", "Gboard Offline Voice")
                setAttribute("android:summary", "Patched build \u00b7 github.com/znbaboy/gboard-offline-voice")
                appendChild("intent") {
                    setAttribute("android:action", "android.intent.action.VIEW")
                    setAttribute("android:data", "https://github.com/znbaboy/gboard-offline-voice")
                }
            }
        }

        // --- Let Gboard see Speech Services by Google (Android 11+ package visibility).
        resourceXml("AndroidManifest.xml").use { manifest ->
            val root = manifest.elements("manifest").first()
            val queries = manifest.elements("queries").firstOrNull() ?: root.appendChild("queries") {}
            listOf(SPEECH_SERVICES_PACKAGE).forEach { pkg ->
                val present = manifest.elements("package").any { it.attribute("android:name") == pkg }
                if (!present) {
                    queries.appendChild("package") {
                        setAttribute("android:name", pkg)
                    }
                }
            }
        }
    }
}

private const val FORMATTER_FILES = "dl.google.com/gboard/klp/experiment/smartdictation/en/"

/** Gboard's punctuation / emoji files (Google's, about 5 MB) and their SHA-256. */
private val FORMATTER_FILE_HASHES = mapOf(
    "punctuation_model.tflite" to
        "75640022c793e9ab92968f59a108318d4dafa8ea95b7ec62d68f516c9ce733cf",
    "capitalization_model.tflite" to
        "30a93b4d656802a21035daa33be1d632cc1086b23299f618f249da554896f775",
    "capitalization_vocab.txt" to
        "38a125c90d28566a13facca5dcf750e9950279ccffb19ed7e656452f9bd441ea",
    "spoken_punctuation_model.tflite" to
        "4bada1e85d43072389a6042852f7a533d9b3c3ca408fe968f2f8c7af6322034e",
    "spoken_punctuation_config.binarypb" to
        "5a22bb42af06aa4dc180c1dbee56cf5e7031d82c48b4ee22a4934415c8fd5afc",
    "spoken_emojis_patterns.binarypb" to
        "b9269968d5febade3ec73a91afae3761bb222df12ebf67cde04127cc0ec07d20",
    "corrections_query_alternatives.binarypb" to
        "d2e5e5e5be8fa16e969327adfce7827816f101072e256573dea7b6ed18de961c",
)

/** How English words sound (Google's, 175 KB), for learning from corrections. */
private const val PRONUNCIATION_FILE = "dl.google.com/android/voice/gboard/g2p_resources/en-US/g2p_resources.zip"
private const val PRONUNCIATION_FILE_HASH = "c734f67772f5bbccc11f92d519c2a0862ca1547ea572e58c90781bd1d718bbdd"

/**
 * Fetches one of those files from Google. On phones, patching runs in a bare process that may not find
 * the system's trusted certificates, so HTTPS is tried as is, then with the certificates read from the
 * system folders. The last resort is plain HTTP, where the file must match its known SHA-256.
 */
private fun downloadGoogleFile(address: String, sha256: String, out: java.io.File) {
    val name = address.substringAfterLast('/')
    val errors = mutableListOf<String>()
    fun attempt(label: String, url: String, checkHash: Boolean, ssl: () -> javax.net.ssl.SSLSocketFactory?): Boolean =
        try {
            val conn = java.net.URI(url).toURL().openConnection() as java.net.HttpURLConnection
            ssl()?.let { (conn as javax.net.ssl.HttpsURLConnection).sslSocketFactory = it }
            conn.connectTimeout = 20_000
            conn.readTimeout = 30_000
            val bytes = try {
                if (conn.responseCode != 200) throw java.io.IOException("HTTP ${conn.responseCode}")
                conn.inputStream.use { it.readBytes() }
            } finally {
                conn.disconnect()
            }
            if (bytes.isEmpty()) throw java.io.IOException("empty file")
            if (checkHash) {
                val hash = java.security.MessageDigest.getInstance("SHA-256").digest(bytes)
                    .joinToString("") { "%02x".format(it) }
                if (hash != sha256) throw java.io.IOException("unexpected file content")
            }
            out.writeBytes(bytes)
            true
        } catch (e: Exception) {
            errors += "$label: $e"
            false
        }
    repeat(2) {
        if (attempt("https", "https://$address", false) { null }) return
        if (attempt("https, system certificates", "https://$address", false) { systemCertificates }) return
        if (attempt("http, checked", "http://$address", true) { null }) return
    }
    throw PatchException(
        "Couldn't download $name from Google. Patching needs internet: check the connection and patch again.\n" +
            errors.distinct().joinToString("\n"),
    )
}

/** TLS that trusts the certificates in the system's own folders (Android 14+, older Android, Linux). */
private val systemCertificates: javax.net.ssl.SSLSocketFactory by lazy {
    val store = java.security.KeyStore.getInstance(java.security.KeyStore.getDefaultType()).apply { load(null, null) }
    val factory = java.security.cert.CertificateFactory.getInstance("X.509")
    val folder = listOf("/apex/com.android.conscrypt/cacerts", "/system/etc/security/cacerts", "/etc/ssl/certs")
        .map { java.io.File(it) }.firstOrNull { !it.listFiles().isNullOrEmpty() }
        ?: throw java.io.IOException("no system certificates found")
    var n = 0
    folder.listFiles()!!.filter { it.isFile }.forEach { f ->
        try {
            f.inputStream().buffered().use { store.setCertificateEntry("ca${n++}", factory.generateCertificate(it)) }
        } catch (_: Exception) {
            // Not a certificate: skip it.
        }
    }
    val trust = javax.net.ssl.TrustManagerFactory.getInstance(javax.net.ssl.TrustManagerFactory.getDefaultAlgorithm())
    trust.init(store)
    javax.net.ssl.SSLContext.getInstance("TLS").apply { init(null, trust.trustManagers, null) }.socketFactory
}

/** Direct AudioManager.requestAudioFocus / abandonAudioFocusRequest(AudioFocusRequest) calls. */
private fun focusCall(insn: com.android.tools.smali.dexlib2.iface.instruction.Instruction): String? {
    if (insn.opcode != Opcode.INVOKE_VIRTUAL) return null
    val ref = (insn as? ReferenceInstruction)?.reference as? MethodReference ?: return null
    if (ref.definingClass != "Landroid/media/AudioManager;" || ref.returnType != "I") return null
    if (ref.parameterTypes.map(CharSequence::toString) != listOf("Landroid/media/AudioFocusRequest;")) return null
    return when (ref.name) {
        "requestAudioFocus" -> "request"
        "abandonAudioFocusRequest" -> "abandon"
        else -> null
    }
}
