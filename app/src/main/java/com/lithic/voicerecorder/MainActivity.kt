package com.lithic.voicerecorder

import android.annotation.SuppressLint
import android.content.ActivityNotFoundException
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.content.res.ColorStateList
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.view.LayoutInflater
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import com.google.android.material.snackbar.Snackbar
import com.lithic.voicerecorder.databinding.ActivityMainBinding
import java.io.File

class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding
    private lateinit var settings: Settings

    private var service: RecordingService? = null
    private var bound = false

    /** The input row's normal text colours, restored once a missing input is back. */
    private lateinit var inputValueColors: ColorStateList

    private val handler = Handler(Looper.getMainLooper())
    private var tickCount = 0

    /** The whole seconds the timer shows, so the 50 ms tick only formats and sets a new value. */
    private var shownSeconds = -1L
    private val timerTick = object : Runnable {
        override fun run() {
            updateTimer()
            updateClipIndicators()
            // Routing rarely changes and each read is a native call, so poll it once a second
            // rather than on every 50 ms frame.
            if (tickCount++ % 20 == 0) updateRoutedInput()
            handler.postDelayed(this, 50)
        }
    }

    /**
     * Redraws the input row, and the input prompt if it's up, when a mic is plugged in or pulled
     * out while the app is on screen.
     */
    private val deviceCallback = object : AudioDeviceCallback() {
        override fun onAudioDevicesAdded(added: Array<out AudioDeviceInfo>?) = onDevicesChanged()
        override fun onAudioDevicesRemoved(removed: Array<out AudioDeviceInfo>?) = onDevicesChanged()
    }

    // --- permission launchers -------------------------------------------------

    private val requestRuntimePerms = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) {
        requesting = false
        if (!PermissionUtil.hasMicPermission(this)) Toast.makeText(this, R.string.mic_needed, Toast.LENGTH_LONG).show()
        advanceSetup()
    }

    private val allFilesAccessLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) {
        refreshUi()
        if (!settings.firstRunComplete) advanceSetup()
    }

    // --- service binding ------------------------------------------------------

    private val connection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, binder: IBinder?) {
            val local = binder as RecordingService.LocalBinder
            service = local.service
            bound = true
            service?.onStopped = { report -> runOnUiThread { onRecordingStopped(report) } }
            service?.onInputPauseChanged = { paused -> runOnUiThread { onInputPauseChanged(paused) } }
            // The service may have been recording since before this Activity existed.
            service?.gainDb = settings.gainDb
            service?.inputDeviceKey = settings.inputDeviceKey
            service?.captureSource = settings.captureSource
            // Also raises the input prompt if the input went while the app was in the background.
            refreshUi()
            // A recording that stopped on an error while we were away still gets reported.
            service?.takeUnreportedStop()?.let { onRecordingStopped(it) }
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            service = null
            bound = false
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        welcomeShown = savedInstanceState?.getBoolean(STATE_WELCOME_SHOWN) ?: false
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)
        binding.root.padBelowActionBar()
        colourStatusBar()
        // Read on every frame while recording; the service is whichever is bound at the time.
        binding.spectrumView.source = { out -> service?.takeSpectrum(out) == true }
        settings = Settings(this)
        inputValueColors = binding.inputValue.textColors

        binding.recordButton.setOnClickListener { onRecordPressed() }
        binding.pauseButton.setOnClickListener { onPausePressed() }
        binding.stopButton.setOnClickListener { onStopPressed() }
        binding.settingsButton.setOnClickListener {
            startActivity(Intent(this, SettingsActivity::class.java))
        }
        binding.recordingsButton.setOnClickListener {
            startActivity(Intent(this, RecordingsActivity::class.java))
        }
        binding.changeFolderButton.setOnClickListener { openDirectoryPicker() }
        binding.openAppInfoButton.setOnClickListener { openAppInfo() }
        binding.openStorageAccessButton.setOnClickListener { openAllFilesAccess() }
        binding.inputRow.setOnClickListener { showInputPicker() }
        setupGainControl()

        // The dialogs report back as fragment results, registered here on every creation, so a
        // dialog Android restores after recreating this Activity still reaches it. That happens
        // after the process is killed while the phone sleeps. A callback set on the old instance
        // would be lost, and "Start recording" would close the dialog and record nothing.
        supportFragmentManager.setFragmentResultListener(PreRecordDialog.REQUEST_KEY, this) { _, result ->
            beginRecording(PreRecordDialog.baseNameOf(result), PreRecordDialog.specOf(result))
        }
        supportFragmentManager.setFragmentResultListener(DirectoryPickerDialog.REQUEST_KEY, this) { _, result ->
            onFolderChosen(DirectoryPickerDialog.pathOf(result))
        }
    }

    // --- input device ---------------------------------------------------------

    /**
     * Single-choice picker over the currently attached capture devices, plus "Automatic". Like the
     * gain slider this works during recording too: the service re-routes the live stream.
     */
    private fun showInputPicker() {
        val options = InputDevices.options(this)
        val labels = (listOf(getString(R.string.input_automatic)) + options.map { it.label })
        val keys = listOf(InputDevices.AUTOMATIC) + options.map { it.key }
        val current = settings.inputDeviceKey
        // A remembered-but-absent device has no row of its own; fall back to highlighting nothing.
        val checked = keys.indexOfFirst { it == current }
            .let { if (it >= 0) it else InputDevices.match(options, current)?.let { m -> keys.indexOf(m.key) } ?: -1 }

        AlertDialog.Builder(this)
            .setTitle(R.string.input_picker_title)
            .setSingleChoiceItems(labels.toTypedArray(), checked) { dialog, which ->
                applyInput(keys[which])
                dialog.dismiss()
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    private fun applyInput(key: String) {
        settings.inputDeviceKey = key
        service?.inputDeviceKey = key
        refreshInputRow()
    }

    private fun refreshInputRow() {
        val options = InputDevices.options(this)
        val key = settings.inputDeviceKey
        binding.inputValue.text = InputDevices.summary(options, key)
        // Red while the chosen input is unplugged: Record will ask for another one rather than
        // use the phone's mic.
        if (InputDevices.isUnavailable(options, key)) {
            binding.inputValue.setTextColor(getColor(R.color.warn_red))
        } else {
            binding.inputValue.setTextColor(inputValueColors)
        }
        updateRoutedInput()
    }

    private fun onDevicesChanged() {
        refreshInputRow()
        syncInputPrompt()
    }

    /**
     * `setPreferredDevice` is a hint, not a guarantee, so while recording we show what capture is
     * actually routed to — and say so plainly when it isn't what was asked for.
     */
    private fun updateRoutedInput() {
        val routed = service?.routedInputLabel()
        if (routed == null) {
            binding.inputRouted.visibility = android.view.View.GONE
            return
        }
        val wanted = settings.inputDeviceKey
        val matched = wanted.isEmpty() ||
            InputDevices.match(InputDevices.options(this), wanted)?.label == routed
        binding.inputRouted.setTextIfChanged(getString(
            if (matched) R.string.input_routed else R.string.input_routed_mismatch, routed
        ))
        binding.inputRouted.visibility = android.view.View.VISIBLE
    }

    // --- chosen input not connected -------------------------------------------

    /**
     * Why the "input not connected" prompt is up. In both cases it lists what's attached now (plus
     * Automatic) and nothing records until an input is chosen. It never falls back to the phone's
     * mic by itself.
     *
     * - [BEFORE_RECORDING]: Record was pressed, or the pre-record dialog confirmed, while the
     *   chosen input is unplugged. Choosing an input carries on to the next step. So does plugging
     *   the missing one back in while the prompt is up. Cancel drops it.
     * - [DURING_RECORDING]: mirrors [RecordingService.pausedForInput]. The input went
     *   mid-recording and the service paused. Choosing an input resumes, because the service
     *   resumes by itself once the selection is one it can record from, and so does plugging the
     *   input back in. "Stay paused" makes the pause the user's ([RecordingService.holdPause]), so
     *   plugging the input back in no longer resumes; back or a tap outside only hides the prompt.
     */
    private enum class InputPrompt { BEFORE_RECORDING, DURING_RECORDING }

    private var inputPrompt: AlertDialog? = null
    private var inputPromptReason: InputPrompt? = null

    /** The keys behind the rows on show, so the prompt is rebuilt only when they change. */
    private var inputPromptKeys: List<String> = emptyList()

    /** What [InputPrompt.BEFORE_RECORDING] carries on with once there's an input. */
    private var inputPromptThen: (() -> Unit)? = null

    /** The user waved the mid-recording prompt away; don't force it back up for the same loss. */
    private var inputPromptDeclined = false

    private fun inputMissing(): Boolean =
        InputDevices.isUnavailable(InputDevices.options(this), settings.inputDeviceKey)

    /** The chosen input is unplugged, so ask for one before recording. [then] runs once there is one. */
    private fun requireInput(then: () -> Unit) {
        closeInputPrompt()
        inputPromptReason = InputPrompt.BEFORE_RECORDING
        inputPromptThen = then
        syncInputPrompt()
    }

    /**
     * Keeps the prompt in step with the service and the attached devices:
     *
     * - raises the mid-recording prompt when the service has paused for a lost input. That
     *   includes a loss that happened while the app was in the background, since this runs on
     *   every rebind, the first moment the user can be asked;
     * - rebuilds the list as devices come and go;
     * - takes the prompt down once it no longer applies.
     */
    private fun syncInputPrompt() {
        val svc = service
        val waiting = svc?.pausedForInput == true
        if (!waiting) inputPromptDeclined = false
        when (inputPromptReason) {
            null -> if (waiting && !inputPromptDeclined) {
                inputPromptReason = InputPrompt.DURING_RECORDING
                showInputPrompt()
            }
            // Once the input is back the service resumes by itself (or already has), and reports
            // it through onInputPauseChanged.
            InputPrompt.DURING_RECORDING ->
                if (waiting && inputMissing()) showInputPrompt() else closeInputPrompt()
            InputPrompt.BEFORE_RECORDING -> when {
                svc?.isRecording == true -> closeInputPrompt()
                inputMissing() -> showInputPrompt()
                else -> {
                    // The missing input was plugged back in: carry on as if it had been chosen.
                    // Not while the Activity is being torn down, since the next step may show a
                    // dialog fragment.
                    val then = inputPromptThen
                    closeInputPrompt()
                    if (!supportFragmentManager.isStateSaved) then?.invoke()
                }
            }
        }
    }

    /**
     * Shows the prompt for [inputPromptReason], or does nothing if it's already up with the
     * current list. When the list has changed it is rebuilt rather than patched, so it keeps the
     * stock AlertDialog list styling.
     */
    // A custom dialog title has no parent to inflate against: AlertController adds it to the
    // dialog's top panel with its own layout params.
    @SuppressLint("InflateParams")
    private fun showInputPrompt() {
        val reason = inputPromptReason ?: return
        if (isFinishing || isDestroyed) return
        val options = InputDevices.options(this)
        val keys = listOf(InputDevices.AUTOMATIC) + options.map { it.key }
        if (inputPrompt?.isShowing == true && keys == inputPromptKeys) return
        val labels = listOf(getString(R.string.input_automatic)) + options.map { it.label }
        val before = reason == InputPrompt.BEFORE_RECORDING

        // Detach the old dialog first, so its dismiss listener doesn't take the rebuild for a "no".
        inputPrompt?.let { old ->
            inputPrompt = null
            old.dismiss()
        }
        inputPromptKeys = keys

        val builder = AlertDialog.Builder(this)
        val header = LayoutInflater.from(builder.context)
            .inflate(R.layout.dialog_input_prompt_title, null)
        header.findViewById<TextView>(R.id.input_prompt_title).setText(
            if (before) R.string.input_missing_title else R.string.input_lost_title
        )
        header.findViewById<TextView>(R.id.input_prompt_message).text = getString(
            if (before) R.string.input_missing_message else R.string.input_lost_message,
            InputDevices.labelFromKey(settings.inputDeviceKey)
        )
        val dialog = builder
            .setCustomTitle(header)
            .setSingleChoiceItems(labels.toTypedArray(), -1) { _, which ->
                onInputPromptChoice(keys[which])
            }
            .setNegativeButton(if (before) R.string.cancel else R.string.stay_paused) { _, _ ->
                // "Stay paused" makes the pause the user's: the input coming back won't resume it.
                // Back or a tap outside only puts the prompt away; the recording still waits.
                if (!before) {
                    service?.holdPause()
                    refreshUi() // the status line no longer says the input is what it waits for
                }
            }
            .create()
        dialog.setOnDismissListener {
            if (inputPrompt !== dialog) return@setOnDismissListener // replaced, or closed by us
            // The user said no: Cancel, back, or a tap outside. (Stay paused ends the wait for the
            // input itself, so refreshUi has closed the prompt by the time this runs.)
            if (inputPromptReason == InputPrompt.DURING_RECORDING) inputPromptDeclined = true
            inputPrompt = null
            inputPromptReason = null
            inputPromptThen = null
            inputPromptKeys = emptyList()
        }
        inputPrompt = dialog
        dialog.show()
    }

    private fun onInputPromptChoice(key: String) {
        val then = inputPromptThen
        closeInputPrompt()
        // Mid-recording this alone resumes: the service carries on by itself once the selection
        // is one it can record from.
        applyInput(key)
        then?.invoke()
    }

    /** Takes the prompt down without counting it as the user declining. */
    private fun closeInputPrompt() {
        val dialog = inputPrompt
        inputPrompt = null
        inputPromptReason = null
        inputPromptThen = null
        inputPromptKeys = emptyList()
        dialog?.dismiss()
    }

    /** The service paused for a lost input (the prompt goes up), or resumed once it had one again. */
    private fun onInputPauseChanged(paused: Boolean) {
        refreshUi()
        if (!paused) {
            val input = InputDevices.summary(InputDevices.options(this), settings.inputDeviceKey)
            Snackbar.make(binding.root, getString(R.string.input_resumed, input), Snackbar.LENGTH_SHORT)
                .show()
        }
    }

    // --- mic gain -------------------------------------------------------------

    /**
     * The gain slider works before *and* during recording: the service pushes changes straight into
     * the running capture loop. Tapping the dB readout snaps back to 0 dB.
     */
    private fun setupGainControl() {
        binding.gainSlider.max = Gain.MAX_DB - Gain.MIN_DB
        binding.gainSlider.progress = settings.gainDb - Gain.MIN_DB
        binding.gainValue.text = Gain.label(settings.gainDb)

        binding.gainSlider.setOnSeekBarChangeListener(object : android.widget.SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(bar: android.widget.SeekBar?, progress: Int, fromUser: Boolean) {
                applyGain(progress + Gain.MIN_DB)
            }
            override fun onStartTrackingTouch(bar: android.widget.SeekBar?) {}
            override fun onStopTrackingTouch(bar: android.widget.SeekBar?) {}
        })

        binding.gainValue.setOnClickListener {
            if (settings.gainDb == 0) return@setOnClickListener
            binding.gainSlider.progress = -Gain.MIN_DB // fires onProgressChanged -> applyGain(0)
            Toast.makeText(this, R.string.gain_reset, Toast.LENGTH_SHORT).show()
        }
    }

    private fun applyGain(db: Int) {
        settings.gainDb = db
        service?.gainDb = db
        binding.gainValue.text = Gain.label(db)
    }

    override fun onStart() {
        super.onStart()
        bindService(Intent(this, RecordingService::class.java), connection, Context.BIND_AUTO_CREATE)
        audioManager().registerAudioDeviceCallback(deviceCallback, handler)
        handler.post(timerTick)
        if (!leftForSettings) {
            // Not while a request is out: its answer is still to come, for this visit.
            if (!requesting) permissionsAsked = false
            storageOffered = false
        }
    }

    override fun onResume() {
        super.onResume()
        // Back from the settings screen (or it never left: some builds' finish at once).
        leftForSettings = false
        refreshUi()
        if (!settings.firstRunComplete) advanceSetup()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        // A recreated screen goes on with the step that was due, not the welcome again.
        outState.putBoolean(STATE_WELCOME_SHOWN, welcomeShown)
    }

    override fun onStop() {
        super.onStop()
        handler.removeCallbacks(timerTick)
        audioManager().unregisterAudioDeviceCallback(deviceCallback)
        if (bound) {
            service?.onStopped = null
            service?.onInputPauseChanged = null
            unbindService(connection)
            bound = false
        }
    }

    override fun onDestroy() {
        // Dismissed here so it isn't leaked across a rotation. If a recording is still waiting
        // on its input, the new instance raises the prompt again once it binds; a setting-up
        // dialog is raised again by the new instance's advanceSetup().
        closeInputPrompt()
        setupDialog?.dismiss()
        super.onDestroy()
    }

    // --- setting up: first run and permissions --------------------------------

    /** Whether the welcome has been shown on this screen: the first run begins with it. */
    private var welcomeShown = false

    /** Whether the permissions have been asked for since the screen last came into view. */
    private var permissionsAsked = false

    /** Whether All files access has been offered since the screen last came into view. */
    private var storageOffered = false

    /**
     * Whether the screen was left for a settings screen it opened: coming back from it isn't
     * coming into view afresh, and what was just offered there isn't offered again at once.
     */
    private var leftForSettings = false

    /** Whether a permission request is out: its result goes on with the setting up. */
    private var requesting = false

    /** The setting-up dialog showing, if one is. */
    private var setupDialog: AlertDialog? = null

    /**
     * Takes the next step of setting the app up, if one is due and none is under way: the welcome
     * (first run), the permissions, All files access (Android 11 and later), the save folder.
     * Which step is next is read off what is missing, not remembered, so a step left half-done
     * (Back, a settings screen that gives no result, the screen recreated) is taken up again,
     * never lost or shown twice over. Permissions are asked for, and All files access offered,
     * once each time the screen comes into view (or Record is pressed): Android denies a request
     * by itself once the user has denied it for good, and the resume that brings must not ask
     * again, for ever.
     */
    private fun advanceSetup() {
        if (setupDialog?.isShowing == true || requesting) return
        if (supportFragmentManager.findFragmentByTag(PICKER_TAG) != null) return
        if (!settings.firstRunComplete && !welcomeShown) {
            welcomeShown = true
            showSetupDialog(
                AlertDialog.Builder(this)
                    .setTitle(R.string.welcome_title)
                    .setMessage(R.string.welcome_message)
                    .setPositiveButton(R.string.grant_permissions) { _, _ -> setupDialog = null; advanceSetup() }
                    .setCancelable(false)
            )
            return
        }
        val runtime = PermissionUtil.runtimePermissionsToRequest(this)
        if (runtime.isNotEmpty() && !permissionsAsked) {
            permissionsAsked = true
            requesting = true
            requestRuntimePerms.launch(runtime)
            return
        }
        // Recording needs the microphone (and storage), not notifications: a refusal of those
        // mustn't hold up the rest.
        if (!PermissionUtil.hasMicPermission(this)) return
        // On API 30+, storage is "All files access", granted on a settings screen; before, it is
        // one of the runtime permissions just asked for.
        if (PermissionUtil.needsAllFilesAccessScreen()) {
            if (storageOffered) return
            storageOffered = true
            showSetupDialog(
                AlertDialog.Builder(this)
                    .setTitle(R.string.all_files_title)
                    .setMessage(R.string.all_files_message)
                    .setPositiveButton(R.string.open_settings) { _, _ -> setupDialog = null; openAllFilesAccess() }
                    .setNegativeButton(R.string.later) { _, _ -> setupDialog = null }
            )
            return
        }
        if (!PermissionUtil.hasStoragePermission(this)) return
        if (settings.saveDirectory == null) {
            showSetupDialog(
                AlertDialog.Builder(this)
                    .setTitle(R.string.choose_save_folder_title)
                    .setMessage(R.string.choose_save_folder_message)
                    .setPositiveButton(R.string.choose_folder) { _, _ -> setupDialog = null; openDirectoryPicker() }
                    .setNegativeButton(R.string.use_default) { _, _ ->
                        setupDialog = null
                        val dir = Settings.defaultSaveDirectory()
                        dir.mkdirs()
                        settings.saveDirectory = dir.absolutePath
                        settings.firstRunComplete = true
                        refreshUi()
                    }
                    .setCancelable(false)
            )
            return
        }
        if (!settings.firstRunComplete) {
            settings.firstRunComplete = true
            refreshUi()
        }
    }

    /** Shows a step's dialog; leaving it with Back ends the round, as Later does. */
    private fun showSetupDialog(builder: AlertDialog.Builder) {
        setupDialog = builder.setOnCancelListener { setupDialog = null }.show()
    }

    /** Whether something the app needs to record is missing: the microphone, storage, the folder. */
    private fun setupMissing(): Boolean = !PermissionUtil.allPermissionsGranted(this) || settings.saveDirectory == null

    /**
     * This app's "All files access" switch. A build without that screen may still have the list of
     * every app's switch; failing both, App info; failing even that (some TVs and cars), the user
     * is told where to look.
     */
    private fun openAllFilesAccess() {
        storageOffered = true
        for (intent in listOfNotNull(PermissionUtil.allFilesAccessIntent(this), PermissionUtil.allFilesAccessListIntent())) {
            try {
                allFilesAccessLauncher.launch(intent)
                leftForSettings = true
                return
            } catch (e: RuntimeException) {
                if (!unreachable(e)) throw e
            }
        }
        // No screen to send the user to; recording needs the access, so setting up can't go on.
        openAppInfo()
    }

    /**
     * App info for this app; or, when the build has no such screen, where to find the switch.
     * Returns whether it opened.
     */
    private fun openAppInfo(): Boolean {
        try {
            startActivity(PermissionUtil.appDetailsIntent(this))
            leftForSettings = true
            return true
        } catch (e: RuntimeException) {
            if (!unreachable(e)) throw e
        }
        Toast.makeText(this, R.string.no_settings_screen, Toast.LENGTH_LONG).show()
        return false
    }

    /** A settings screen the build lacks, or won't let this app open (not exported). */
    private fun unreachable(e: RuntimeException) = e is ActivityNotFoundException || e is SecurityException

    // --- directory picker -----------------------------------------------------

    /** The choice comes back through [onFolderChosen]; see the result listeners in onCreate. */
    private fun openDirectoryPicker() {
        DirectoryPickerDialog.new(settings.saveDirectory ?: Settings.defaultSaveDirectory().absolutePath)
            .show(supportFragmentManager, PICKER_TAG)
    }

    private fun onFolderChosen(path: String) {
        settings.saveDirectory = path
        refreshUi()
        // The first run is complete only once nothing is missing, which setting up decides.
        if (!settings.firstRunComplete) advanceSetup()
    }

    // --- recording ------------------------------------------------------------

    private fun onRecordPressed() {
        if (setupMissing()) {
            // Asked for: whatever was answered before, the user wants to record now.
            permissionsAsked = false
            storageOffered = false
            advanceSetup()
            return
        }
        if (service?.isRecording == true) return
        // The chosen input is unplugged: ask for one now rather than record from the phone's mic.
        if (inputMissing()) {
            requireInput { onRecordPressed() }
            return
        }

        // Confirming it calls beginRecording(), through the result listener in onCreate.
        PreRecordDialog.new(settings.startingBaseName()).show(supportFragmentManager, "pre_record")
    }

    private fun beginRecording(baseName: String, spec: AudioFormatSpec) {
        // Checked again here as well as on Record, because the input can be unplugged while the
        // pre-record dialog is up.
        if (inputMissing()) {
            requireInput { beginRecording(baseName, spec) }
            return
        }
        val dir = settings.saveDirectoryFile()
        if (!dir.exists()) dir.mkdirs()
        if (!dir.canWrite()) {
            Toast.makeText(this, R.string.folder_not_writable, Toast.LENGTH_LONG).show()
            return
        }

        val outFile = StorageUtil.uniqueTakeFile(dir, baseName, spec.format.extension)

        // Ensure the service is started (so it survives unbinding) before issuing the command.
        startService(Intent(this, RecordingService::class.java))
        val svc = service
        if (svc == null) {
            Toast.makeText(this, R.string.service_not_ready, Toast.LENGTH_SHORT).show()
            return
        }
        try {
            svc.startRecording(spec, outFile)
            // Remember what the user typed (not the `_2`-suffixed result) so the next take of the
            // same thing starts from the same name.
            settings.rememberBaseName(baseName)
        } catch (_: InputUnavailableException) {
            // Unplugged in the moment between the check above and the service's own.
            requireInput { beginRecording(baseName, spec) }
        } catch (t: Throwable) {
            AlertDialog.Builder(this)
                .setTitle(R.string.recording_failed)
                .setMessage(t.message ?: t.javaClass.simpleName)
                .setPositiveButton(R.string.ok, null)
                .show()
        }
        refreshUi()
    }

    private fun onPausePressed() {
        val svc = service ?: return
        if (!svc.isRecording) return
        if (svc.isPaused) {
            // Refused while the chosen input is missing: the service waits for it instead, and
            // refreshUi() raises the prompt. Pressing Resume is a request, so the prompt shows
            // even if it was waved away earlier.
            if (!svc.resumeRecording()) inputPromptDeclined = false
        } else {
            svc.pauseRecording()
        }
        refreshUi()
    }

    private fun onStopPressed() {
        service?.stopRecording()
        // onRecordingStopped() will fire via the callback.
        refreshUi()
    }

    /**
     * The report's file is what's on disk, its error why it ended early, if it did. Both are set when
     * capture failed partway: the part before the failure was kept, and the user needs to hear both
     * halves. Either way, a recording that clipped also says where, and what to do about it.
     */
    private fun onRecordingStopped(report: RecordingService.StopReport) {
        refreshUi()
        val file = report.file
        val error = report.error
        val advice = clipAdvice(report.clips.clippedAt)?.let { getString(it) }
        // A WAV on a card that went on in parts: said after the name.
        val parts = report.parts.takeIf { it.isNotEmpty() }?.let { getString(R.string.saved_in_parts, it.joinToString(", ") { p -> p.name }) }
        if (error != null && file != null) {
            val message = getString(R.string.recording_ended_with_error_message, error, file.name) + (parts?.let { "\n\n$it" } ?: "")
            AlertDialog.Builder(this)
                .setTitle(R.string.recording_ended_with_error)
                .setMessage(if (advice != null) "$message\n\n$advice" else message)
                .setPositiveButton(R.string.ok, null)
                .show()
        } else if (error != null) {
            AlertDialog.Builder(this)
                .setTitle(R.string.recording_failed)
                .setMessage(error)
                .setPositiveButton(R.string.ok, null)
                .show()
        } else if (file != null) {
            val saved = if (advice != null) {
                getString(R.string.saved_as_clipped, advice, file.name)
            } else {
                getString(R.string.saved_as, file.name)
            }
            val message = saved + (parts?.let { "\n$it" } ?: "")
            // A take split in parts is news worth the time to read.
            Snackbar.make(binding.root, message, if (parts != null) PARTS_NOTICE_MS else Snackbar.LENGTH_LONG)
                .setTextMaxLines(5) // the advice, a long file name and the parts need more than the default 2
                .setAction(R.string.play) {
                    startActivity(Intent(this, RecordingsActivity::class.java).putExtra(RecordingsActivity.EXTRA_PLAY, file.path))
                }
                .show()
        } else {
            // A clean stop, and nothing there: deleted while it was being made.
            Snackbar.make(binding.root, R.string.recording_file_gone, Snackbar.LENGTH_LONG).show()
        }
    }

    /** The advice for a recording that clipped [where], or null for one that didn't. */
    private fun clipAdvice(where: ClippedAt?): Int? = when (where) {
        ClippedAt.INPUT -> R.string.clipped_input
        ClippedAt.GAIN -> R.string.clipped_gain
        ClippedAt.BOTH -> R.string.clipped_both
        null -> null
    }

    // --- UI state -------------------------------------------------------------

    private fun refreshUi() {
        val recording = service?.isRecording == true
        val paused = service?.isPaused == true
        val visible = android.view.View.VISIBLE
        val gone = android.view.View.GONE

        binding.recordButton.isEnabled = !recording
        binding.recordButton.visibility = if (recording) gone else visible
        binding.pauseButton.visibility = if (recording) visible else gone
        binding.pauseButton.setText(if (paused) R.string.resume else R.string.pause)
        binding.stopButton.isEnabled = recording
        binding.stopButton.visibility = if (recording) visible else gone
        // Keep the meter on screen while recording; it flattens on its own while paused.
        binding.spectrumView.setActive(recording)

        // Show the sideload "All files access" how-to only while that permission is still missing.
        binding.permissionNote.visibility =
            if (PermissionUtil.needsAllFilesAccessScreen()) android.view.View.VISIBLE
            else android.view.View.GONE

        binding.folderPath.text = settings.saveDirectory ?: getString(R.string.no_folder_chosen)

        // Picked up here (not just on bind) because Settings can change it while we're stopped.
        service?.captureSource = settings.captureSource
        refreshInputRow()

        val spec = settings.defaultSpec()
        binding.defaultFormatText.text = getString(
            R.string.default_summary,
            spec.format.displayName,
            AudioFormatSpec.hzLabel(spec.sampleRate),
            if (spec.format.compressed) "${spec.bitrateKbps} kbps" else getString(R.string.lossless)
        )

        val dir = settings.saveDirectoryFile()
        binding.storageText.text = getString(
            R.string.storage_estimate,
            StorageUtil.availableTimeText(dir, spec),
            StorageUtil.formatBytes(StorageUtil.freeBytes(dir))
        )

        binding.statusText.text = when {
            recording && service?.pausedForInput == true -> getString(R.string.status_paused_input)
            recording && paused -> getString(R.string.status_paused)
            recording -> getString(R.string.status_recording)
            else -> getString(R.string.status_idle)
        }
        updateTimer()
        syncInputPrompt()
    }

    /** The two CLIP lights: the input row's for audio that arrives clipped, the gain row's for the gain clipping it. */
    private fun updateClipIndicators() {
        fun lit(on: Boolean) = if (on) android.view.View.VISIBLE else android.view.View.INVISIBLE
        binding.inputClipText.visibility = lit(service?.isInputClipping() == true)
        binding.gainClipText.visibility = lit(service?.isGainClipping() == true)
    }

    private fun audioManager(): AudioManager =
        getSystemService(Context.AUDIO_SERVICE) as AudioManager

    private fun updateTimer() {
        val ms = service?.elapsedMillis() ?: 0L
        val totalSec = ms / 1000
        if (totalSec == shownSeconds) return // polled every 50 ms; it changes once a second
        shownSeconds = totalSec
        binding.timerText.text = RecordingFiles.clock(ms, padMinutes = true)
    }
}

/** The folder picker's fragment tag: while it shows, setting up waits for its answer. */
/** How long the message after a take split in parts stays up. */
private const val PARTS_NOTICE_MS = 8_000

private const val PICKER_TAG = "dir_picker"

private const val STATE_WELCOME_SHOWN = "welcomeShown"
