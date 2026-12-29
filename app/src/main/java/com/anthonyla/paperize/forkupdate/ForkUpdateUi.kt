package com.anthonyla.paperize.forkupdate

import android.content.Intent
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.core.net.toUri
import androidx.lifecycle.compose.LifecycleEventEffect
import com.anthonyla.paperize.R
import com.anthonyla.paperize.presentation.common.components.SettingText
import com.anthonyla.paperize.presentation.common.components.SettingsRow
import kotlinx.coroutines.launch

/**
 * Automatic gate: runs on every foreground return, but the checker itself enforces the
 * 48-hour throttle and stamps only completed checks, so an ordinary resume costs one
 * preference read and nothing else. A version the user skipped is never auto-offered.
 */
@Composable
fun ForkUpdateHost() {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var offer by remember { mutableStateOf<ForkUpdateChecker.CheckResult.Offer?>(null) }
    var stuckOffer by remember { mutableStateOf<ForkUpdateChecker.CheckResult.Stuck?>(null) }
    var busy by remember { mutableStateOf(false) }
    var canInstall by remember { mutableStateOf(ForkUpdateChecker.hasInstallPermission(context)) }
    var downloadProgress by remember { mutableStateOf<Float?>(null) }

    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) {
        // Returning from the system install-permission setting re-labels the
        // still-open dialog's button from Update to Install.
        canInstall = ForkUpdateChecker.hasInstallPermission(context)
        if (offer == null && stuckOffer == null && !busy) {
            scope.launch {
                when (val result = ForkUpdateChecker.check(context, force = false)) {
                    is ForkUpdateChecker.CheckResult.Offer ->
                        if (!result.skippedByUser) {
                            offer = result
                        }
                    is ForkUpdateChecker.CheckResult.Stuck ->
                        if (!result.skippedByUser) {
                            stuckOffer = result
                        }
                    else -> Unit
                }
            }
        }
    }

    offer?.let { current ->
        ForkUpdateDialog(
            release = current.release,
            busy = busy,
            progress = downloadProgress,
            installReady = canInstall,
            onUpdate = {
                if (!ForkUpdateChecker.hasInstallPermission(context)) {
                    // Permission first, before any download: the dialog stays open behind
                    // the system setting, and returning users tap Install directly.
                    ForkUpdateChecker.openInstallPermissionSettings(context)
                } else {
                    busy = true
                    downloadProgress = null
                    scope.launch {
                        try {
                            val apkFile = ForkUpdateChecker.downloadApk(context, current.release) { fraction ->
                                downloadProgress = fraction
                            }
                            ForkUpdateChecker.installDownloadedApk(context, apkFile)
                            offer = null
                        } catch (e: Exception) {
                            // Keep the dialog for a retry; the manual row in Settings shows
                            // failures with a summary line.
                        }
                        busy = false
                        downloadProgress = null
                    }
                }
            },
            onLater = { offer = null },
            onSkip = {
                ForkUpdateChecker.markSkipped(context, current.release.versionCode)
                offer = null
            },
        )
    }

    stuckOffer?.let { current ->
        ForkUpdateStuckDialog(
            upstreamVersionName = current.upstreamVersionName,
            onOpenGitHub = {
                context.startActivity(
                    Intent(Intent.ACTION_VIEW, "https://github.com/piknockyou/Paperize/actions".toUri()),
                )
                stuckOffer = null
            },
            onLater = { stuckOffer = null },
            onDontRemind = {
                ForkUpdateChecker.markStuckSkipped(context, current.upstreamVersionName)
                stuckOffer = null
            },
        )
    }
}

/**
 * Manual check row for the Settings About group: ignores the 48-hour automatic gate, and a
 * user who explicitly asks is shown even a version they previously chose not to be asked
 * about. Kept in this fork-owned file so the upstream Settings screen carries only the
 * import and this one call.
 */
@Composable
fun ForkUpdateSettingsSection() {
    val context = LocalContext.current
    // Fork builds only: manual check ignores the 48-hour automatic gate, and a user who
    // explicitly asks is shown even a version they previously chose not to be asked about.
    var forkUpdateSummary by remember { mutableStateOf("") }
    var forkUpdateOffer by remember { mutableStateOf<ForkUpdateChecker.CheckResult.Offer?>(null) }
    var forkUpdateStuckOffer by remember { mutableStateOf<ForkUpdateChecker.CheckResult.Stuck?>(null) }
    var forkUpdateBusy by remember { mutableStateOf(false) }
    var forkUpdateCanInstall by remember { mutableStateOf(ForkUpdateChecker.hasInstallPermission(context)) }
    var forkUpdateProgress by remember { mutableStateOf<Float?>(null) }
    val forkUpdateScope = rememberCoroutineScope()
    val forkUpdateCheckingText = stringResource(R.string.fork_update__summary_checking)
    val forkUpdateUpToDateText = stringResource(R.string.fork_update__summary_up_to_date)
    val forkUpdateFailedText = stringResource(R.string.fork_update__summary_failed)
    val forkUpdateStuckTemplate = stringResource(R.string.fork_update__summary_stuck)
    val forkUpdatePermissionText = stringResource(R.string.fork_update__summary_permission)

    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) {
        forkUpdateCanInstall = ForkUpdateChecker.hasInstallPermission(context)
    }

    SettingsRow(
        onClick = {
            if (!forkUpdateBusy) {
                forkUpdateBusy = true
                forkUpdateSummary = forkUpdateCheckingText
                forkUpdateScope.launch {
                    when (val result = ForkUpdateChecker.check(context, force = true)) {
                        is ForkUpdateChecker.CheckResult.Offer -> forkUpdateOffer = result
                        is ForkUpdateChecker.CheckResult.Stuck -> {
                            forkUpdateStuckOffer = result
                            forkUpdateSummary = forkUpdateStuckTemplate.replace(
                                "{version}",
                                result.upstreamVersionName,
                            )
                        }
                        ForkUpdateChecker.CheckResult.UpToDate ->
                            forkUpdateSummary = forkUpdateUpToDateText
                        else ->
                            forkUpdateSummary = forkUpdateFailedText
                    }
                    forkUpdateBusy = false
                }
            }
        },
    ) {
        SettingText(
            title = stringResource(R.string.fork_update__check__title),
            description = forkUpdateSummary.ifEmpty {
                stringResource(R.string.fork_update__summary_idle)
            },
        )
    }

    forkUpdateOffer?.let { current ->
        ForkUpdateDialog(
            release = current.release,
            busy = forkUpdateBusy,
            progress = forkUpdateProgress,
            installReady = forkUpdateCanInstall,
            onUpdate = {
                if (!ForkUpdateChecker.hasInstallPermission(context)) {
                    // Permission first, before any download: the dialog stays open
                    // behind the system setting; returning users tap Install directly.
                    forkUpdateSummary = forkUpdatePermissionText
                    ForkUpdateChecker.openInstallPermissionSettings(context)
                } else {
                    forkUpdateBusy = true
                    forkUpdateProgress = null
                    forkUpdateScope.launch {
                        try {
                            val apkFile =
                                ForkUpdateChecker.downloadApk(context, current.release) { fraction ->
                                    forkUpdateProgress = fraction
                                }
                            ForkUpdateChecker.installDownloadedApk(context, apkFile)
                            forkUpdateOffer = null
                        } catch (e: Exception) {
                            forkUpdateSummary = forkUpdateFailedText
                        }
                        forkUpdateBusy = false
                        forkUpdateProgress = null
                    }
                }
            },
            onLater = { forkUpdateOffer = null },
            onSkip = {
                ForkUpdateChecker.markSkipped(context, current.release.versionCode)
                forkUpdateOffer = null
            },
        )
    }

    forkUpdateStuckOffer?.let { current ->
        ForkUpdateStuckDialog(
            upstreamVersionName = current.upstreamVersionName,
            onOpenGitHub = {
                context.startActivity(
                    Intent(Intent.ACTION_VIEW, "https://github.com/piknockyou/Paperize/actions".toUri()),
                )
                forkUpdateStuckOffer = null
            },
            onLater = { forkUpdateStuckOffer = null },
            onDontRemind = {
                ForkUpdateChecker.markStuckSkipped(context, current.upstreamVersionName)
                forkUpdateStuckOffer = null
            },
        )
    }
}

@Composable
fun ForkUpdateDialog(
    release: ForkUpdatePolicy.LatestForkRelease,
    busy: Boolean,
    progress: Float?,
    installReady: Boolean,
    onUpdate: () -> Unit,
    onLater: () -> Unit,
    onSkip: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = { if (!busy) onLater() },
        title = { Text(stringResource(R.string.fork_update__title)) },
        text = {
            Column {
                val message = if (busy) {
                    val base = stringResource(R.string.fork_update__downloading)
                    if (progress != null) "$base · ${(progress * 100).toInt()} %" else base
                } else {
                    stringResource(R.string.fork_update__dialog_message)
                        .replace("{version}", release.versionName)
                }
                Text(message)
                if (busy) {
                    Spacer(modifier = Modifier.height(12.dp))
                    LinearProgressIndicator(
                        progress = { progress ?: 0f },
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
            }
        },
        confirmButton = {
            Row {
                TextButton(onClick = onSkip, enabled = !busy) {
                    Text(stringResource(R.string.fork_update__action_skip_version))
                }
                TextButton(onClick = onUpdate, enabled = !busy) {
                    Text(
                        stringResource(
                            if (installReady) {
                                R.string.fork_update__action_install
                            } else {
                                R.string.fork_update__action_update
                            },
                        ),
                    )
                }
            }
        },
        dismissButton = {
            TextButton(onClick = onLater, enabled = !busy) {
                Text(stringResource(R.string.fork_update__action_later))
            }
        },
    )
}

@Composable
fun ForkUpdateStuckDialog(
    upstreamVersionName: String,
    onOpenGitHub: () -> Unit,
    onLater: () -> Unit,
    onDontRemind: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onLater,
        title = { Text(stringResource(R.string.fork_stuck__title)) },
        text = {
            Text(
                stringResource(R.string.fork_stuck__dialog_message)
                    .replace("{version}", upstreamVersionName),
            )
        },
        confirmButton = {
            Row {
                TextButton(onClick = onDontRemind) {
                    Text(stringResource(R.string.fork_update__action_skip_stuck))
                }
                TextButton(onClick = onOpenGitHub) {
                    Text(stringResource(R.string.fork_update__action_open_github))
                }
            }
        },
        dismissButton = {
            TextButton(onClick = onLater) {
                Text(stringResource(R.string.fork_update__action_later))
            }
        },
    )
}
