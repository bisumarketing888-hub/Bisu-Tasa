package com.example.automation

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.graphics.Path
import android.graphics.Rect
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.text.TextUtils
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.text.Normalizer

/**
 * AccessibilityService strictly scoped to WhatsApp Business (com.whatsapp.w4b) and WhatsApp
 * (com.whatsapp). Remains completely dormant unless [AutoSendOrchestrator.isRunning] is active.
 *
 * Reliability & safety guarantees:
 * 1) Strict step-by-step pacing via [AutoSendOrchestrator.canPerformNextAction] and
 *    [AutoSendOrchestrator.scheduleNextActionAfter] so actions run calmly one-by-one rather than
 *    firing simultaneously.
 * 2) Strict anti-microphone / anti-wrong-button guard: NEVER taps voice-note / mic / audio /
 *    record / camera / attach buttons, and NEVER taps the bottom-right FAB if WhatsApp is already
 *    inside the Chat screen during Media Preview confirmation.
 * 3) Inspects `windows` (not only `rootInActiveWindow`) so the WhatsApp Business window is always
 *    found even when the soft keyboard (IME) currently holds input focus after typing a search.
 * 4) Uses real touch gestures (`dispatchGesture`) to tap the group row and Next / Send buttons,
 *    falling back to virtual ACTION_CLICK if needed.
 */
class WhatsAppAutoSendService : AccessibilityService() {

    private val mainHandler = Handler(Looper.getMainLooper())
    private var isProcessingWindow = false

    private val pollingRunnable = object : Runnable {
        override fun run() {
            if (!AutoSendOrchestrator.isRunning()) return
            val waRoot = findWhatsAppWindowRoot()
            if (waRoot != null) {
                processActiveWindow(waRoot)
            }
            if (AutoSendOrchestrator.isRunning()) {
                mainHandler.postDelayed(this, POLL_INTERVAL_MS)
            }
        }
    }

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
        _isConnectedFlow.value = true
        // Immediately sync the Keep-Alive Foreground Service so Xiaomi HyperOS keeps this session resident
        AutomationKeepAliveService.syncFromBackground(applicationContext)
    }

    override fun onUnbind(intent: Intent?): Boolean {
        stopActivePollingLoop()
        if (instance === this) {
            instance = null
            _isConnectedFlow.value = false
        }
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
        stopActivePollingLoop()
        if (instance === this) {
            instance = null
            _isConnectedFlow.value = false
        }
        super.onDestroy()
    }

    override fun onInterrupt() {
        stopActivePollingLoop()
    }

    fun startActivePollingLoop() {
        mainHandler.removeCallbacks(pollingRunnable)
        mainHandler.postDelayed(pollingRunnable, POLL_INTERVAL_MS)
    }

    fun stopActivePollingLoop() {
        mainHandler.removeCallbacks(pollingRunnable)
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (!AutoSendOrchestrator.isRunning()) return
        val pkg = event?.packageName?.toString()
        if (pkg != null && pkg != "com.whatsapp.w4b" && pkg != "com.whatsapp") {
            // Even if IME fired an event, check WhatsApp window underneath during search
            if (!AutoSendOrchestrator.searchTextTypedInCurrentPhase) return
        }

        val waRoot = findWhatsAppWindowRoot() ?: return
        processActiveWindow(waRoot)
    }

    /**
     * Finds the WhatsApp Business / WhatsApp application window root even if the soft keyboard
     * (IME) is currently the focused window.
     */
    private fun findWhatsAppWindowRoot(): AccessibilityNodeInfo? {
        val active = rootInActiveWindow
        val activePkg = active?.packageName?.toString().orEmpty()
        if (active != null && (activePkg == "com.whatsapp.w4b" || activePkg == "com.whatsapp")) {
            return active
        }
        val allWindows = runCatching { windows }.getOrNull().orEmpty()
        for (win in allWindows) {
            if (win.type == AccessibilityWindowInfo.TYPE_APPLICATION) {
                val root = win.root ?: continue
                val pkg = root.packageName?.toString().orEmpty()
                if (pkg == "com.whatsapp.w4b" || pkg == "com.whatsapp") {
                    return root
                }
            }
        }
        return null
    }

    private fun processActiveWindow(root: AccessibilityNodeInfo) {
        if (isProcessingWindow) return
        val job = AutoSendOrchestrator.currentJob ?: return
        val phase = AutoSendOrchestrator.status.value.phase
        val now = System.currentTimeMillis()
        if (!AutoSendOrchestrator.canPerformNextAction(now)) return

        isProcessingWindow = true
        try {
            val pkg = root.packageName?.toString() ?: job.targetPackage

            when (phase) {
                AutoSendPhase.STEP1_SELECTING_GROUP -> {
                    handleGroupSelectionScreen(
                        root = root,
                        pkg = pkg,
                        job = job,
                        isStep1 = true,
                    )
                }

                AutoSendPhase.STEP1_CONFIRMING_MEDIA -> {
                    handleMediaPreviewSend(
                        root = root,
                        pkg = pkg,
                        job = job,
                    )
                }

                AutoSendPhase.STEP2_SENDING_DIFF_IN_CHAT -> {
                    handleDirectChatDifferentialSend(
                        root = root,
                        pkg = pkg,
                        job = job,
                    )
                }

                AutoSendPhase.STEP2_SELECTING_GROUP_FALLBACK -> {
                    handleGroupSelectionScreen(
                        root = root,
                        pkg = pkg,
                        job = job,
                        isStep1 = false,
                    )
                }

                AutoSendPhase.STEP2_CONFIRMING_TEXT_FALLBACK -> {
                    handleDirectChatDifferentialSend(
                        root = root,
                        pkg = pkg,
                        job = job,
                    )
                }

                AutoSendPhase.STEP1_SENT_WAITING_STEP2,
                AutoSendPhase.IDLE -> Unit
            }
        } finally {
            isProcessingWindow = false
        }
    }

    private fun handleGroupSelectionScreen(
        root: AccessibilityNodeInfo,
        pkg: String,
        job: AutoSendJob,
        isStep1: Boolean,
    ) {
        val groupName = job.targetGroupName
        val stepDelayMs = job.stepDelayMs

        // 1. Check if WhatsApp Business ALREADY moved to Media Preview or Chat screen
        if (isStep1 && isStrictMediaPreviewScreen(root, pkg)) {
            AutoSendOrchestrator.onStep1GroupConfirmed()
            return
        }
        if (!isStep1 && findChatEntryInput(root, pkg) != null) {
            AutoSendOrchestrator.onStep2GroupConfirmedFallback()
            return
        }

        val now = System.currentTimeMillis()

        // 2. If we already tapped the group row and paused, tap the green Next / Send FAB
        if (AutoSendOrchestrator.groupRowClickedInCurrentPhase) {
            val confirmFab = findSendOrNextButton(root, pkg, allowKeyboardAwareFabFallback = true)
            if (confirmFab != null) {
                AutoSendOrchestrator.updateStatusText("Paso 3/4: Confirmando grupo seleccionado...")
                if (tapNodeWithGestureOrClick(confirmFab)) {
                    if (isStep1) {
                        AutoSendOrchestrator.onStep1GroupConfirmed()
                    } else {
                        AutoSendOrchestrator.onStep2GroupConfirmedFallback()
                    }
                    return
                }
            }

            // If enough time passed since tapping the row and no FAB appeared yet, allow a clean retry
            if (now - AutoSendOrchestrator.lastRowTapTimeMs > (stepDelayMs + 2_500L) &&
                AutoSendOrchestrator.groupRowTapAttempts < 3
            ) {
                AutoSendOrchestrator.groupRowClickedInCurrentPhase = false
            } else {
                return
            }
        }

        // 3. Measure exact search bar bottom so we NEVER tap inside the search box or top bar
        val searchEditText = findSearchEditText(root, pkg)
        val searchBarBottomY = if (searchEditText != null) {
            val r = Rect()
            searchEditText.getBoundsInScreen(r)
            (r.bottom + 8).coerceAtLeast(140)
        } else {
            val screen = Rect()
            root.getBoundsInScreen(screen)
            (screen.height() * 0.11f).toInt().coerceAtLeast(140)
        }

        // 4. Find the matching group row strictly BELOW the search bar
        val matchingRow = findSelectableGroupRow(
            root = root,
            pkg = pkg,
            groupName = groupName,
            minTopY = searchBarBottomY,
            allowSingleResultFallback = AutoSendOrchestrator.searchTextTypedInCurrentPhase,
        )
        if (matchingRow != null) {
            AutoSendOrchestrator.updateStatusText("Paso 2/4: Seleccionando \"$groupName\"...")
            if (tapNodeWithGestureOrClick(matchingRow)) {
                AutoSendOrchestrator.groupRowClickedInCurrentPhase = true
                AutoSendOrchestrator.groupRowTapAttempts += 1
                AutoSendOrchestrator.lastRowTapTimeMs = now
                AutoSendOrchestrator.scheduleNextActionAfter(stepDelayMs)
                return
            }
        }

        // 5. If group isn't visible yet, type the group name into the Search bar and wait calmly
        if (searchEditText != null) {
            if (!AutoSendOrchestrator.searchTextTypedInCurrentPhase) {
                val queryText = buildSearchQuery(groupName)
                val args = Bundle().apply {
                    putCharSequence(
                        AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE,
                        queryText,
                    )
                }
                if (searchEditText.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)) {
                    AutoSendOrchestrator.searchTextTypedInCurrentPhase = true
                    AutoSendOrchestrator.scheduleNextActionAfter(stepDelayMs)
                    AutoSendOrchestrator.updateStatusText("Paso 1/4: Buscando \"$groupName\"...")
                }
            }
            return
        }

        // 6. Tap the Search icon to reveal the Search bar
        if (!AutoSendOrchestrator.searchTriggeredInCurrentPhase) {
            val searchButton = findSearchButton(root, pkg)
            if (searchButton != null && tapNodeWithGestureOrClick(searchButton)) {
                AutoSendOrchestrator.searchTriggeredInCurrentPhase = true
                AutoSendOrchestrator.scheduleNextActionAfter(minOf(stepDelayMs, 2_500L))
                AutoSendOrchestrator.updateStatusText("Paso 1/4: Abriendo buscador en WhatsApp...")
            }
        }
    }

    private fun handleMediaPreviewSend(
        root: AccessibilityNodeInfo,
        pkg: String,
        job: AutoSendJob,
    ) {
        if (AutoSendOrchestrator.step1SendTapped) return

        // CRITICAL SAFETY GUARD 1: If WhatsApp has already entered the Chat conversation screen
        // (e.g. ContactPicker sent directly or Media Preview already completed), NEVER tap
        // anything in the chat (no Forward/Reenviar button, no Microphone). Mark complete cleanly!
        if (isChatConversationScreen(root, pkg)) {
            if (System.currentTimeMillis() - AutoSendOrchestrator.enteredMediaPreviewAtMs >= 1_200L) {
                AutoSendOrchestrator.step1SendTapped = true
                AutoSendOrchestrator.onStep1ImageSent()
            }
            return
        }

        // CRITICAL SAFETY GUARD 2: Verify we left ContactPicker AND are genuinely on Media Preview
        val stillOnContactPicker = isContactPickerScreen(root, pkg)
        if (stillOnContactPicker) {
            return
        }

        val onMediaPreview = isStrictMediaPreviewScreen(root, pkg) ||
            (hasExplicitSendButton(root, pkg) && !hasVoiceOrMicButton(root))
        if (!onMediaPreview) {
            return
        }

        // CRITICAL SAFETY GUARD 3: Wait calmly so WhatsApp finishes attaching the PNG image
        // and replacing any placeholder icon with the real Send button
        val now = System.currentTimeMillis()
        val requiredMediaSettleMs = job.stepDelayMs.coerceAtLeast(3_000L)
        if (now - AutoSendOrchestrator.enteredMediaPreviewAtMs < requiredMediaSettleMs) {
            return
        }

        // Ensure caption is populated if WhatsApp didn't pre-fill EXTRA_TEXT
        val captionNode = findCaptionInput(root, pkg)
        if (captionNode != null && !AutoSendOrchestrator.mediaCaptionFilledInCurrentPhase) {
            val existingText = captionNode.text?.toString().orEmpty().trim()
            val looksPlaceholder = existingText.isBlank() ||
                existingText.contains("comentario", ignoreCase = true) ||
                existingText.contains("caption", ignoreCase = true)
            if (looksPlaceholder) {
                val args = Bundle().apply {
                    putCharSequence(
                        AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE,
                        job.imageCaption,
                    )
                }
                if (captionNode.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)) {
                    AutoSendOrchestrator.mediaCaptionFilledInCurrentPhase = true
                    AutoSendOrchestrator.scheduleNextActionAfter(minOf(job.stepDelayMs, 2_500L))
                    AutoSendOrchestrator.updateStatusText("Paso 4/4: Cargando descripción y preparando envío...")
                    return
                }
            } else {
                AutoSendOrchestrator.mediaCaptionFilledInCurrentPhase = true
            }
        }

        // Only tap a verified Send button (strictly excluding mic/voice/audio/camera/record buttons)
        val allowFabFallback = isStrictMediaPreviewScreen(root, pkg) && !hasVoiceOrMicButton(root)
        val sendButton = findSendOrNextButton(
            root = root,
            pkg = pkg,
            allowKeyboardAwareFabFallback = allowFabFallback,
        )
        if (sendButton != null && !isForbiddenActionNode(sendButton)) {
            // Lock single-tap BEFORE dispatching gesture so no second tap can ever hit the chat screen
            AutoSendOrchestrator.step1SendTapped = true
            AutoSendOrchestrator.updateStatusText("Paso 4/4: Enviando imagen y diferencial...")
            if (tapNodeWithGestureOrClick(sendButton)) {
                AutoSendOrchestrator.onStep1ImageSent()
            } else {
                AutoSendOrchestrator.step1SendTapped = false
                AutoSendOrchestrator.scheduleNextActionAfter(2_000L)
            }
        }
    }

    private fun handleDirectChatDifferentialSend(
        root: AccessibilityNodeInfo,
        pkg: String,
        job: AutoSendJob,
    ) {
        if (AutoSendOrchestrator.step2SendTapped) return
        val entryNode = findChatEntryInput(root, pkg) ?: return
        val currentText = entryNode.text?.toString().orEmpty()

        if (!currentText.contains("DIFERENCIAL", ignoreCase = true) &&
            !AutoSendOrchestrator.step2TextTypedInChat
        ) {
            val args = Bundle().apply {
                putCharSequence(
                    AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE,
                    job.differentialMessage,
                )
            }
            if (entryNode.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)) {
                AutoSendOrchestrator.step2TextTypedInChat = true
                // Wait so WhatsApp switches the bottom-right button from Microphone to Send!
                AutoSendOrchestrator.scheduleNextActionAfter(job.stepDelayMs.coerceAtLeast(2_500L))
            }
            return
        }

        // In chat screen, NEVER use blind FAB fallback (would hit Microphone if text wasn't recognized)
        val sendButton = findSendOrNextButton(root, pkg, allowKeyboardAwareFabFallback = false)
        if (sendButton != null && !isForbiddenActionNode(sendButton)) {
            AutoSendOrchestrator.step2SendTapped = true
            if (tapNodeWithGestureOrClick(sendButton)) {
                AutoSendOrchestrator.onStep2DifferentialSent()
            } else {
                AutoSendOrchestrator.step2SendTapped = false
                AutoSendOrchestrator.scheduleNextActionAfter(2_000L)
            }
        }
    }

    /**
     * Dispatches a genuine screen touch gesture at the center of [node] (preferred on Android
     * + WhatsApp Business because RecyclerView touch handlers and FABs always respond to
     * real taps), falling back to virtual ACTION_CLICK if gesture dispatch isn't accepted.
     */
    private fun tapNodeWithGestureOrClick(node: AccessibilityNodeInfo): Boolean {
        val rect = Rect()
        node.getBoundsInScreen(rect)
        if (rect.width() > 4 && rect.height() > 4 && rect.centerX() > 0 && rect.centerY() > 0) {
            val tapped = performRealTap(rect.centerX().toFloat(), rect.centerY().toFloat())
            if (tapped) return true
        }
        return clickNodeOrParent(node)
    }

    private fun performRealTap(x: Float, y: Float): Boolean {
        return try {
            val path = Path().apply { moveTo(x, y) }
            val stroke = GestureDescription.StrokeDescription(path, 0L, 75L)
            val gesture = GestureDescription.Builder().addStroke(stroke).build()
            dispatchGesture(gesture, null, null)
        } catch (_: Exception) {
            false
        }
    }

    private fun isContactPickerScreen(root: AccessibilityNodeInfo, pkg: String): Boolean {
        if (isStrictMediaPreviewScreen(root, pkg)) return false
        if (findSearchEditText(root, pkg) != null) return true
        if (root.findAccessibilityNodeInfosByViewId("$pkg:id/contactpicker_row_name")
                ?.isNotEmpty() == true
        ) {
            return true
        }
        return false
    }

    /**
     * Returns true when WhatsApp is showing a Chat conversation window (never Media Preview or
     * ContactPicker). Protects against ever tapping Forward (Reenviar) or Microphone inside Chat.
     */
    private fun isChatConversationScreen(root: AccessibilityNodeInfo, pkg: String): Boolean {
        if (findChatEntryInput(root, pkg) != null) return true
        val chatOnlyIds = listOf(
            "$pkg:id/voice_note_btn",
            "$pkg:id/conversation_contact_name",
            "$pkg:id/conversation_contact",
            "$pkg:id/input_attach_button",
            "$pkg:id/forward",
        )
        for (id in chatOnlyIds) {
            if (root.findAccessibilityNodeInfosByViewId(id)
                    ?.any { it.isVisibleToUser && hasValidBounds(it) } == true
            ) {
                return true
            }
        }
        return false
    }

    private fun isStrictMediaPreviewScreen(root: AccessibilityNodeInfo, pkg: String): Boolean {
        if (isChatConversationScreen(root, pkg)) return false
        if (findCaptionInput(root, pkg) != null) return true
        val mediaToolbarIds = listOf(
            "$pkg:id/crop",
            "$pkg:id/doodle",
            "$pkg:id/hd_button",
            "$pkg:id/add_caption",
            "$pkg:id/send_media_btn",
            "$pkg:id/media_composer_send_btn",
            "$pkg:id/media_preview_caption",
            "$pkg:id/caption_layout",
            "$pkg:id/media_preview_pager",
            "$pkg:id/photo_preview",
        )
        for (id in mediaToolbarIds) {
            if (root.findAccessibilityNodeInfosByViewId(id)?.isNotEmpty() == true) {
                return true
            }
        }
        return findFirstByContentDescription(
            root = root,
            keywords = listOf(
                "recortar",
                "crop",
                "dibujar",
                "anade un comentario",
                "add a caption",
                "calidad hd",
                "girar",
                "rotate",
            ),
            rejectForbidden = false,
            exactOrPrefixOnly = false,
        ) != null
    }

    private fun hasExplicitSendButton(root: AccessibilityNodeInfo, pkg: String): Boolean {
        val explicitIds = listOf(
            "$pkg:id/send",
            "$pkg:id/send_media_btn",
            "$pkg:id/media_composer_send_btn",
        )
        for (id in explicitIds) {
            val match = root.findAccessibilityNodeInfosByViewId(id)
                ?.firstOrNull { it.isEnabled && hasValidBounds(it) && !isForbiddenActionNode(it) }
            if (match != null) return true
        }
        return findFirstByContentDescription(
            root = root,
            keywords = listOf("enviar", "send"),
            rejectForbidden = true,
            exactOrPrefixOnly = true,
        ) != null
    }

    private fun hasVoiceOrMicButton(root: AccessibilityNodeInfo): Boolean {
        val allNodes = collectAllNodes(root)
        return allNodes.any { node ->
            val resId = node.viewIdResourceName.orEmpty().lowercase()
            val desc = normalizeText(node.contentDescription?.toString().orEmpty())
            resId.contains("voice_note") ||
                resId.contains("ptt") ||
                desc.contains("mensaje de voz") ||
                desc.contains("nota de voz") ||
                desc.contains("voice message") ||
                desc.contains("grabar audio") ||
                desc.contains("pausar")
        }
    }

    /**
     * Strict safety check preventing the service from EVER tapping microphone, voice-note,
     * audio recording, camera, attachment, emoji, call, or delete buttons.
     */
    private fun isForbiddenActionNode(node: AccessibilityNodeInfo): Boolean {
        val resId = node.viewIdResourceName.orEmpty().lowercase()
        val desc = normalizeText(node.contentDescription?.toString().orEmpty())
        val text = normalizeText(node.text?.toString().orEmpty())
        val combined = "$resId $desc $text"

        return FORBIDDEN_ACTION_KEYWORDS.any { keyword ->
            combined.contains(keyword)
        }
    }

    /**
     * Walks the ENTIRE WhatsApp window tree below [minTopY] to find the selectable row matching
     * [groupName] (works even with Spannable highlighted search text!). If search is active and
     * only 1 row appears below the search bar, automatically selects it.
     */
    private fun findSelectableGroupRow(
        root: AccessibilityNodeInfo,
        pkg: String,
        groupName: String,
        minTopY: Int,
        allowSingleResultFallback: Boolean,
    ): AccessibilityNodeInfo? {
        val normalizedTarget = normalizeText(groupName)
        val alphaTarget = normalizeAlphaNumeric(groupName)
        val screen = Rect()
        root.getBoundsInScreen(screen)
        val maxRowBottomY = (screen.height() * 0.90f).toInt()

        val allNodes = collectAllNodes(root)

        // Filter non-editable visible text nodes strictly below the search bar
        val textCandidates = allNodes.filter { node ->
            if (isEditableNode(node)) return@filter false
            val txt = node.text?.toString()?.trim().orEmpty()
            if (txt.isEmpty()) return@filter false
            val resId = node.viewIdResourceName.orEmpty().lowercase()
            if (resId.contains("search") || resId.contains("selected") || resId.contains("chip")) {
                return@filter false
            }
            val rect = Rect()
            node.getBoundsInScreen(rect)
            rect.top >= minTopY &&
                rect.bottom <= maxRowBottomY &&
                rect.width() > 30 &&
                rect.height() > 12
        }

        // 1. Exact normalized match on contact/group row name (full or emoji-stripped)
        textCandidates.firstOrNull { node ->
            val raw = node.text?.toString().orEmpty()
            !isSectionHeader(raw) && (
                normalizeText(raw) == normalizedTarget ||
                    (alphaTarget.length >= 3 && normalizeAlphaNumeric(raw) == alphaTarget)
                )
        }?.let { return findRowContainerOrSelf(it, minTopY) }

        // 2. Partial normalized match (handles emojis or prefixes like "COTIZACIÓN DE BISU 888📊📈")
        textCandidates.firstOrNull { node ->
            val raw = node.text?.toString().orEmpty()
            val norm = normalizeText(raw)
            val alpha = normalizeAlphaNumeric(raw)
            !isSectionHeader(raw) && (
                (norm.length >= 2 && (norm.contains(normalizedTarget) || normalizedTarget.contains(norm))) ||
                    (alphaTarget.length >= 3 && alpha.length >= 3 && (alpha.contains(alphaTarget) || alphaTarget.contains(alpha)))
                )
        }?.let { return findRowContainerOrSelf(it, minTopY) }

        // 3. Known ContactPicker row view IDs (even if text didn't match exact spelling)
        if (allowSingleResultFallback) {
            val rowNameIds = setOf(
                "$pkg:id/contactpicker_row_name",
                "$pkg:id/conversations_row_contact_name",
                "$pkg:id/chat_name",
                "$pkg:id/contactpicker_row_content",
            )
            val idRows = allNodes.filter { node ->
                val resId = node.viewIdResourceName.orEmpty()
                if (resId !in rowNameIds) return@filter false
                val rect = Rect()
                node.getBoundsInScreen(rect)
                rect.top >= minTopY && rect.bottom <= maxRowBottomY && rect.height() >= 30
            }
            if (idRows.size == 1) {
                return findRowContainerOrSelf(idRows.first(), minTopY)
            }

            // 4. Single clickable item inside RecyclerView/ListView below the search bar
            val singleListItem = findSingleClickableListRow(allNodes, minTopY, maxRowBottomY)
            if (singleListItem != null) {
                return singleListItem
            }
        }

        return null
    }

    private fun findRowContainerOrSelf(
        textNode: AccessibilityNodeInfo,
        minTopY: Int,
    ): AccessibilityNodeInfo {
        var current: AccessibilityNodeInfo? = textNode
        var depth = 0
        while (current != null && depth < 5) {
            val rect = Rect()
            current.getBoundsInScreen(rect)
            if (current.isClickable &&
                rect.top >= minTopY - 24 &&
                rect.height() in 60..320
            ) {
                return current
            }
            current = current.parent
            depth++
        }
        return textNode
    }

    private fun findSingleClickableListRow(
        allNodes: List<AccessibilityNodeInfo>,
        minTopY: Int,
        maxBottomY: Int,
    ): AccessibilityNodeInfo? {
        for (node in allNodes) {
            val cls = node.className?.toString().orEmpty()
            if (cls.contains("RecyclerView") || cls.contains("ListView")) {
                val listRect = Rect()
                node.getBoundsInScreen(listRect)
                if (listRect.height() < 150) continue

                val rowChildren = mutableListOf<AccessibilityNodeInfo>()
                for (i in 0 until node.childCount) {
                    val child = node.getChild(i) ?: continue
                    val r = Rect()
                    child.getBoundsInScreen(r)
                    val childText = collectSubtreeText(child)
                    if (r.top >= minTopY - 12 &&
                        r.bottom <= maxBottomY &&
                        r.height() in 75..320 &&
                        childText.isNotBlank() &&
                        !isSectionHeader(childText)
                    ) {
                        rowChildren.add(child)
                    }
                }
                if (rowChildren.size == 1) {
                    return rowChildren.first()
                }
            }
        }
        return null
    }

    private fun isSectionHeader(text: String): Boolean {
        val norm = normalizeText(text)
        return norm in setOf(
            "chats frecuentes",
            "chats recientes",
            "contactos frecuentes",
            "otros contactos",
            "contactos en whatsapp",
            "grupos",
            "chats",
            "frequently contacted",
            "recent chats",
            "other contacts",
            "groups",
            "enviar a...",
            "enviar a",
            "send to...",
            "send to",
            "reenviar a...",
        )
    }

    private fun collectSubtreeText(node: AccessibilityNodeInfo): String {
        val sb = StringBuilder()
        val queue = ArrayDeque<AccessibilityNodeInfo>()
        queue.add(node)
        while (queue.isNotEmpty()) {
            val n = queue.removeFirst()
            val t = n.text?.toString()?.trim().orEmpty()
            if (t.isNotEmpty()) {
                if (sb.isNotEmpty()) sb.append(' ')
                sb.append(t)
            }
            for (i in 0 until n.childCount) {
                n.getChild(i)?.let { queue.add(it) }
            }
        }
        return sb.toString()
    }

    private fun collectAllNodes(root: AccessibilityNodeInfo): List<AccessibilityNodeInfo> {
        val result = ArrayList<AccessibilityNodeInfo>(96)
        val queue = ArrayDeque<AccessibilityNodeInfo>()
        queue.add(root)
        while (queue.isNotEmpty()) {
            val n = queue.removeFirst()
            result.add(n)
            for (i in 0 until n.childCount) {
                n.getChild(i)?.let { queue.add(it) }
            }
        }
        return result
    }

    private fun findSearchButton(root: AccessibilityNodeInfo, pkg: String): AccessibilityNodeInfo? {
        val ids = listOf(
            "$pkg:id/menuitem_search",
            "$pkg:id/search_button",
            "$pkg:id/search_icon",
        )
        for (id in ids) {
            root.findAccessibilityNodeInfosByViewId(id)
                ?.firstOrNull { it.isVisibleToUser }
                ?.let { return it }
        }
        return findFirstByContentDescription(
            root = root,
            keywords = listOf("buscar", "search"),
            rejectForbidden = false,
            exactOrPrefixOnly = false,
        )
    }

    private fun findSearchEditText(root: AccessibilityNodeInfo, pkg: String): AccessibilityNodeInfo? {
        val ids = listOf(
            "$pkg:id/search_src_text",
            "$pkg:id/search_input",
            "$pkg:id/search_bar_text",
            "$pkg:id/search_et",
        )
        for (id in ids) {
            root.findAccessibilityNodeInfosByViewId(id)
                ?.firstOrNull { it.isVisibleToUser }
                ?.let { return it }
        }
        return findFirstEditableNode(root, excludeChatEntry = true)
    }

    private fun findCaptionInput(root: AccessibilityNodeInfo, pkg: String): AccessibilityNodeInfo? {
        val editableOnlyIds = listOf(
            "$pkg:id/caption",
            "$pkg:id/caption_entry",
            "$pkg:id/mention_entry",
            "$pkg:id/media_preview_caption",
        )
        for (id in editableOnlyIds) {
            root.findAccessibilityNodeInfosByViewId(id)
                ?.firstOrNull { it.isVisibleToUser && isEditableNode(it) }
                ?.let { return it }
        }
        // Media Preview's clickable "Añade un comentario..." placeholder (never exists in Chat)
        root.findAccessibilityNodeInfosByViewId("$pkg:id/add_caption")
            ?.firstOrNull { it.isVisibleToUser }
            ?.let { return it }
        return null
    }

    private fun findChatEntryInput(root: AccessibilityNodeInfo, pkg: String): AccessibilityNodeInfo? {
        val ids = listOf("$pkg:id/entry")
        for (id in ids) {
            root.findAccessibilityNodeInfosByViewId(id)
                ?.firstOrNull { it.isVisibleToUser }
                ?.let { return it }
        }
        return null
    }

    private fun findSendOrNextButton(
        root: AccessibilityNodeInfo,
        pkg: String,
        allowKeyboardAwareFabFallback: Boolean,
    ): AccessibilityNodeInfo? {
        val ids = listOf(
            "$pkg:id/send",
            "$pkg:id/next_btn",
            "$pkg:id/next_button",
            "$pkg:id/send_media_btn",
            "$pkg:id/media_composer_send_btn",
            "$pkg:id/fab",
        )
        for (id in ids) {
            root.findAccessibilityNodeInfosByViewId(id)
                ?.firstOrNull { it.isEnabled && hasValidBounds(it) && !isForbiddenActionNode(it) }
                ?.let { return it }
        }
        // Strictly match exact/prefix Send or Next labels — NEVER "reenviar" or "forward"
        findFirstByContentDescription(
            root = root,
            keywords = listOf("enviar", "send", "siguiente", "next", "listo", "done"),
            rejectForbidden = true,
            exactOrPrefixOnly = true,
        )?.let { return it }

        if (allowKeyboardAwareFabFallback) {
            return findRightSideActionFab(root)
        }
        return null
    }

    /**
     * Locates WhatsApp's green circular Send / Next FAB on the right side of the screen,
     * including when pushed upward above an open soft keyboard (top >= 35% of screen height),
     * while strictly rejecting voice-note / microphone / camera / attachment buttons.
     */
    private fun findRightSideActionFab(root: AccessibilityNodeInfo): AccessibilityNodeInfo? {
        val screen = Rect()
        root.getBoundsInScreen(screen)
        if (screen.width() <= 0 || screen.height() <= 0) return null

        val minLeft = (screen.width() * 0.70f).toInt()
        val minTop = (screen.height() * 0.35f).toInt()
        val allNodes = collectAllNodes(root)
        var lowestRightFab: AccessibilityNodeInfo? = null
        var lowestTop = -1

        for (node in allNodes) {
            if (!node.isClickable || !node.isEnabled || isEditableNode(node)) continue
            if (isForbiddenActionNode(node)) continue
            val rect = Rect()
            node.getBoundsInScreen(rect)
            val isFabSized = rect.width() in 85..260 && rect.height() in 85..260
            val aspectOk = rect.width() <= rect.height() * 1.4 && rect.height() <= rect.width() * 1.4
            if (isFabSized && aspectOk && rect.left >= minLeft && rect.top >= minTop) {
                if (rect.top > lowestTop) {
                    lowestTop = rect.top
                    lowestRightFab = node
                }
            }
        }
        return lowestRightFab
    }

    private fun hasValidBounds(node: AccessibilityNodeInfo): Boolean {
        val rect = Rect()
        node.getBoundsInScreen(rect)
        return rect.width() > 10 && rect.height() > 10 && rect.left >= 0 && rect.top >= 0
    }

    private fun findFirstByContentDescription(
        root: AccessibilityNodeInfo,
        keywords: List<String>,
        rejectForbidden: Boolean,
        exactOrPrefixOnly: Boolean = false,
    ): AccessibilityNodeInfo? {
        val allNodes = collectAllNodes(root)
        for (node in allNodes) {
            if (rejectForbidden && isForbiddenActionNode(node)) continue
            val desc = normalizeText(node.contentDescription?.toString().orEmpty())
            if (desc.isNotEmpty() && node.isEnabled && hasValidBounds(node)) {
                val matched = if (exactOrPrefixOnly) {
                    keywords.any { kw -> desc == kw || desc.startsWith("$kw ") }
                } else {
                    keywords.any { kw -> desc == kw || desc.startsWith("$kw ") || desc.contains(kw) }
                }
                if (matched) {
                    return node
                }
            }
        }
        return null
    }

    private fun findFirstEditableNode(
        root: AccessibilityNodeInfo,
        excludeChatEntry: Boolean,
    ): AccessibilityNodeInfo? {
        val allNodes = collectAllNodes(root)
        for (node in allNodes) {
            if (isEditableNode(node) && hasValidBounds(node)) {
                val resId = node.viewIdResourceName.orEmpty()
                if (!excludeChatEntry || !resId.endsWith(":id/entry")) {
                    return node
                }
            }
        }
        return null
    }

    private fun isEditableNode(node: AccessibilityNodeInfo): Boolean {
        return node.isEditable || node.className?.toString()?.contains("EditText") == true
    }

    private fun normalizeText(input: String): String {
        val decomposed = Normalizer.normalize(input.trim().lowercase(), Normalizer.Form.NFD)
        return decomposed.replace(Regex("\\p{InCombiningDiacriticalMarks}+"), "")
    }

    /**
     * Strips emojis and special symbols keeping only normalized letters, digits, and single spaces.
     * Prevents WhatsApp search or Accessibility text mismatches caused by emojis (e.g. 📊📈).
     */
    private fun normalizeAlphaNumeric(input: String): String {
        return normalizeText(input)
            .replace(Regex("[^a-z0-9\\s]"), " ")
            .replace(Regex("\\s+"), " ")
            .trim()
    }

    /**
     * Builds a clean search query for WhatsApp Business ContactPicker.
     * If the group name contains emojis alongside readable text (e.g. "COTIZACIÓN DE BISU 888📊📈"),
     * strips trailing/embedded emojis so WhatsApp's search box always matches the group reliably.
     */
    private fun buildSearchQuery(groupName: String): String {
        val trimmed = groupName.trim()
        val stripped = trimmed
            .replace(Regex("[\\p{So}\\p{Cs}\\uFE0F\\u200D]+"), " ")
            .replace(Regex("\\s+"), " ")
            .trim()
        return if (stripped.length >= 3) stripped else trimmed
    }

    private fun clickNodeOrParent(node: AccessibilityNodeInfo): Boolean {
        var current: AccessibilityNodeInfo? = node
        var depth = 0
        while (current != null && depth < 7) {
            if (current.isClickable && current.isEnabled) {
                return current.performAction(AccessibilityNodeInfo.ACTION_CLICK)
            }
            current = current.parent
            depth++
        }
        return false
    }

    companion object {
        private const val POLL_INTERVAL_MS = 650L

        private val FORBIDDEN_ACTION_KEYWORDS = listOf(
            "voice",
            "mic",
            "audio",
            "ptt",
            "record",
            "grabar",
            "grabacion",
            "nota de voz",
            "mensaje de voz",
            "reenviar",
            "forward",
            "compartir",
            "share",
            "responder",
            "reply",
            "reaccionar",
            "react",
            "estado",
            "status",
            "historia",
            "story",
            "camera",
            "camara",
            "attach",
            "adjuntar",
            "clip",
            "emoji",
            "sticker",
            "call",
            "llamar",
            "video_call",
            "videollamada",
            "pause",
            "pausar",
            "delete",
            "eliminar",
            "discard",
            "descartar",
            "cancel",
        )

        @Volatile
        var instance: WhatsAppAutoSendService? = null
            private set

        private val _isConnectedFlow = MutableStateFlow(false)
        val isConnectedFlow: StateFlow<Boolean> = _isConnectedFlow.asStateFlow()

        /**
         * Returns true only when Android currently has a live, bound instance of the
         * AccessibilityService (detects when HyperOS/Android paused or killed the service).
         */
        fun isServiceConnected(): Boolean = instance != null

        /**
         * When waking up from overnight sleep at 9:00 AM, Android may take a few hundred milliseconds
         * to bind [WhatsAppAutoSendService] after spawning the process. This helper waits calmly up
         * to [timeoutMs] whenever the service is enabled in system settings before giving up.
         */
        suspend fun waitForServiceConnection(
            context: Context,
            timeoutMs: Long = 5_000L,
        ): Boolean {
            if (isServiceConnected()) return true
            if (!isServiceEnabled(context)) return false
            val deadline = System.currentTimeMillis() + timeoutMs
            while (System.currentTimeMillis() < deadline) {
                if (isServiceConnected()) return true
                delay(250L)
            }
            return isServiceConnected()
        }

        fun isServiceEnabled(context: Context): Boolean {
            if (instance != null) return true
            val expectedComponent = ComponentName(context, WhatsAppAutoSendService::class.java)
            val enabledServices = Settings.Secure.getString(
                context.contentResolver,
                Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES,
            ) ?: return false

            val splitter = TextUtils.SimpleStringSplitter(':')
            splitter.setString(enabledServices)
            while (splitter.hasNext()) {
                val componentName = ComponentName.unflattenFromString(splitter.next())
                if (componentName == expectedComponent) return true
            }
            return false
        }
    }
}
