/*
 * Copyright 2026 Morphe.
 * https://github.com/MorpheApp/morphe-patches
 *
 * Original hard forked code:
 * https://github.com/ReVanced/revanced-patches/commit/724e6d61b2ecd868c1a9a37d465a688e83a74799
 *
 * See the included NOTICE file for GPLv3 Section 7 terms that apply to Morphe contributions.
 */

package app.morphe.patches.youtube.misc.gms

import app.morphe.patcher.extensions.InstructionExtensions.addInstructions
import app.morphe.patcher.extensions.InstructionExtensions.getInstruction
import app.morphe.patcher.util.getFreeRegisterProvider
import app.morphe.patcher.util.p0Register
import app.morphe.patcher.util.smali.ExternalLabel
import app.morphe.patches.shared.PrimeMethodFingerprint
import app.morphe.patches.shared.misc.gms.EXTENSION_CLASS
import app.morphe.patches.shared.misc.gms.gmsCoreSupportPatch
import app.morphe.patches.shared.misc.gms.gmsCoreSupportResourcePatch
import app.morphe.patches.youtube.misc.extension.sharedExtensionPatch
import app.morphe.patches.youtube.misc.gms.Constants.MORPHE_YOUTUBE_PACKAGE_NAME
import app.morphe.patches.youtube.misc.gms.Constants.YOUTUBE_PACKAGE_NAME
import app.morphe.patches.youtube.misc.gms.Constants.YOUTUBE_PACKAGE_SIGNATURE
import app.morphe.patches.youtube.misc.playservice.is_21_30_or_greater
import app.morphe.patches.youtube.misc.playservice.is_21_34_or_greater
import app.morphe.patches.youtube.misc.playservice.is_21_39_or_greater
import app.morphe.patches.youtube.misc.playservice.is_21_45_or_greater
import app.morphe.patches.youtube.misc.playservice.versionCheckPatch
import app.morphe.patches.youtube.misc.settings.PreferenceScreen
import app.morphe.patches.youtube.misc.settings.settingsPatch
import app.morphe.patches.youtube.misc.spoof.spoofVideoStreamsPatch
import app.morphe.patches.youtube.shared.Constants.COMPATIBILITY_YOUTUBE
import app.morphe.patches.youtube.shared.YouTubeActivityOnCreateFingerprint
import com.android.tools.smali.dexlib2.builder.instruction.BuilderInstruction21t
import com.android.tools.smali.dexlib2.iface.instruction.OneRegisterInstruction

@Suppress("unused")
val gmsCoreSupportPatch = gmsCoreSupportPatch(
    fromPackageName = YOUTUBE_PACKAGE_NAME,
    toPackageNameDefault = MORPHE_YOUTUBE_PACKAGE_NAME,
    spoofedPackageSignature = YOUTUBE_PACKAGE_SIGNATURE,
    primeMethodFingerprint = PrimeMethodFingerprint,
    mainActivityOnCreateFingerprint = YouTubeActivityOnCreateFingerprint,
    extensionPatch = sharedExtensionPatch,
    gmsCoreSupportResourcePatchFactory = ::gmsCoreSupportResourcePatch,
    useLegacyGnpFingerprint = { !is_21_45_or_greater },
    // 21.34 - 21.38 have no GNP API key code.
    patchGnpApiKeyHeaders = { !is_21_34_or_greater || is_21_39_or_greater },
    executeBlock = {
        // Adapt official Morphe PR #5844 to YouTube only. The shared support patch
        // has already applied package replacements before this execution block.
        // Reuse the scanner's existing skip-provider branch; never filter by name,
        // device address, or the discovered receiver identity.
        CastProviderScanFingerprint.let {
            it.method.apply {
                val index = it.instructionMatches.last().index
                val skipProvider = getInstruction<BuilderInstruction21t>(index)
                addInstructions(
                    index + 1,
                    """
                        iget-object t0, v${skipProvider.registerA}, Landroid/content/pm/ServiceInfo;->packageName:Ljava/lang/String;
                        invoke-static { t0 }, Lapp/morphe/extension/youtube/cast/CastProviderIdentity;->isOriginalPlayServices(Ljava/lang/String;)Z
                        move-result t0
                        if-nez t0, :next_provider
                    """,
                    ExternalLabel("next_provider", skipProvider.target.location.instruction!!)
                )
            }
        }

        if (is_21_30_or_greater) {
            val initializer = InitializeCastSdkClientFingerprint.match()
            initializer.method.apply {
                val context = getInstruction<OneRegisterInstruction>(initializer.instructionMatches[0].index).registerA
                val insertIndex = initializer.instructionMatches[1].index
                val register = getFreeRegisterProvider(insertIndex, 1, p0Register, context).getFreeRegister()
                addInstructions(
                    insertIndex,
                    """
                        invoke-static/range { v$context .. v$context }, $EXTENSION_CLASS->hasCastControllerService(Landroid/content/Context;)Z
                        move-result v$register
                        if-nez v$register, :initialize_cast
                        return-void
                        :initialize_cast
                        nop
                    """
                )
            }
        }

        // GmsCore allows the capabilities it can not look up, which makes every account a supervised account.
        AccountHasCapabilitiesFingerprint.method.addInstructions(
            0,
            """
                invoke-static/range { p2 .. p2 }, $EXTENSION_CLASS->denySupervisedAccountCapability([Ljava/lang/String;)Z
                move-result v0
                if-eqz v0, :ask_gms_core
                # Same result as Google Play services for accounts without the capability.
                const/4 v0, 0x2
                invoke-static { v0 }, Ljava/lang/Integer;->valueOf(I)Ljava/lang/Integer;
                move-result-object v0
                return-object v0
                :ask_gms_core
                nop
            """
        )
    }
) {
    dependsOn(
        sharedExtensionPatch,
        versionCheckPatch,
        spoofVideoStreamsPatch,
        deviceComplianceCheckPatch
    )

    compatibleWith(COMPATIBILITY_YOUTUBE)
}

private fun gmsCoreSupportResourcePatch() = gmsCoreSupportResourcePatch(
    fromPackageName = YOUTUBE_PACKAGE_NAME,
    toPackageNameDefault = MORPHE_YOUTUBE_PACKAGE_NAME,
    spoofedPackageSignature = YOUTUBE_PACKAGE_SIGNATURE,
    screen = PreferenceScreen.MISC,
    block = {
        dependsOn(
            settingsPatch,
            accountCredentialsInvalidTextPatch
        )
    }
)
