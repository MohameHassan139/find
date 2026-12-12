package com.example.myapplication.chat.ui.chat

import android.content.Context
import android.os.Build
import android.os.Bundle
import android.view.View
import androidx.activity.viewModels
import com.example.myapplication.BaseActivity
import com.example.myapplication.BottomNavHelper
import androidx.recyclerview.widget.LinearLayoutManager
import com.bumptech.glide.Glide
import com.example.myapplication.R
import com.example.myapplication.chat.model.Conversation
import com.example.myapplication.chat.model.ReportTargetType
import com.example.myapplication.chat.utils.DateUtils
import com.example.myapplication.chat.utils.LastSentManager
import com.example.myapplication.chat.utils.Result
import com.example.myapplication.databinding.ActivityChatBinding
import com.example.myapplication.utils.AvatarLoader
import com.example.myapplication.utils.LocaleHelper
import com.example.myapplication.utils.ModerationDialogs
import com.example.myapplication.utils.ModerationState
import com.example.myapplication.utils.SwipeRefreshHelper
import android.text.SpannableString
import android.text.Editable
import android.text.TextWatcher
import android.text.style.ForegroundColorSpan
import androidx.appcompat.app.AlertDialog
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import com.example.myapplication.push.PushEvents
import com.example.myapplication.push.FcmService
import android.app.NotificationManager
import com.example.myapplication.utils.toast

class ChatActivity : BaseActivity() {

    companion object {
        const val EXTRA_CONVERSATION = "extra_conversation"
    }

    private lateinit var binding: ActivityChatBinding
    private val viewModel: ChatViewModel by viewModels()
    private lateinit var adapter: MessagesAdapter
    private lateinit var conversation: Conversation

    /** True while a send request is in flight; keeps the send button disabled. */
    private var isSending = false

    override fun attachBaseContext(newBase: Context) {
        super.attachBaseContext(LocaleHelper.wrap(newBase))
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        LocaleHelper.applyLocale(this)
        super.onCreate(savedInstanceState)
        binding = ActivityChatBinding.inflate(layoutInflater)
        setContentView(binding.root)
        applyWindowInsets()

        conversation = intent.getParcelableExtra(EXTRA_CONVERSATION)!!

        lifecycleScope.launch { ModerationState.refresh() }

        setupToolbar()
        setupRecyclerView()
        setupSendButton()
        setupObservers()
        setupKeyboardHandling()

        viewModel.init(
            convId = conversation.id,
            otherUserId = conversation.otherUser?.id ?: 0,
            initialLastSeen = conversation.otherUser?.lastSeenAt,
            initialIsOnline = conversation.otherUser?.isOnline
        )

        lifecycleScope.launch {
            PushEvents.messageReceived.collect { convId ->
                if (convId.isEmpty() || convId == conversation.id) {
                    viewModel.refreshMessagesSilently()
                }
            }
        }

        // Re-evaluate the 45-second online window periodically while visible so stale
        // timestamps transition from "Online" to "Last seen …" even without new events.
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.RESUMED) {
                while (true) {
                    delay(15_000L)
                    val presence = viewModel.otherUserPresence.value
                    updateStatus(
                        lastSeenAt = presence?.lastSeenAt ?: conversation.otherUser?.lastSeenAt,
                        isOnlineFlag = presence?.isOnline ?: conversation.otherUser?.isOnline
                    )
                }
            }
        }
    }

    override fun onResume() {
        super.onResume()
        FcmService.activeConversationId = conversation.id
        viewModel.onScreenResumed()
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
        nm?.cancel(conversation.id.hashCode())
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            // Also clear any system-posted FCM notifications for this conversation
            nm?.activeNotifications?.forEach { sbn ->
                if (sbn.id != conversation.id.hashCode()) {
                    val extras = sbn.notification?.extras
                    val targetConv = extras?.getString("conversation_id") ?: extras?.getString("target_id")
                    if (targetConv == conversation.id) {
                        nm.cancel(sbn.tag, sbn.id)
                    }
                }
            }
        }
        BottomNavHelper.refreshChatBadge(this)
    }

    override fun onPause() {
        super.onPause()
        if (FcmService.activeConversationId == conversation.id) {
            FcmService.activeConversationId = null
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        if (FcmService.activeConversationId == conversation.id) {
            FcmService.activeConversationId = null
        }
    }

    private fun setupKeyboardHandling() {
        // Store original padding
        val originalPaddingBottom = binding.llMessageInputBar.paddingBottom
        
        // Handle keyboard insets to move input bar above keyboard
        ViewCompat.setOnApplyWindowInsetsListener(binding.llMessageInputBar) { view, insets ->
            val imeInsets = insets.getInsets(WindowInsetsCompat.Type.ime())
            val navBarInsets = insets.getInsets(WindowInsetsCompat.Type.navigationBars())
            
            // Add 8dp spacing between keyboard and input bar
            val spacingDp = 8
            val spacingPx = (spacingDp * resources.displayMetrics.density).toInt()
            
            // Apply bottom padding to push input bar above keyboard with spacing
            val bottomPadding = if (imeInsets.bottom > 0) {
                imeInsets.bottom + spacingPx
            } else {
                navBarInsets.bottom + originalPaddingBottom
            }
            
            view.setPadding(
                view.paddingLeft,
                view.paddingTop,
                view.paddingRight,
                bottomPadding
            )
            
            // Scroll to bottom when keyboard appears
            if (imeInsets.bottom > 0 && adapter.itemCount > 0) {
                binding.rvMessages.post {
                    binding.rvMessages.smoothScrollToPosition(adapter.itemCount - 1)
                }
            }
            
            WindowInsetsCompat.CONSUMED
        }
    }

    private fun setupToolbar() {
        val otherName = conversation.otherUser?.name
        val otherAvatar = conversation.otherUser?.avatar

        binding.tvChatName.text = otherName ?: getString(R.string.chat_default_name)
        updateStatus(conversation.otherUser?.lastSeenAt, conversation.otherUser?.isOnline)

        AvatarLoader.loadCircle(binding.ivChatAvatar, otherAvatar)

        findViewById<android.widget.ImageButton>(R.id.btnBack).setOnClickListener { finishWithPop() }
        findViewById<android.widget.ImageButton>(R.id.btnMenu).setOnClickListener {
            startMenuActivity()
        }

        binding.btnChatModeration.visibility = View.VISIBLE
        binding.btnChatModeration.setOnClickListener { showChatOptionsMenu() }
    }

    private fun updateStatus(lastSeenAt: String?, isOnlineFlag: Boolean? = null) {
        val (statusText, isOnline) = DateUtils.formatLastSeen(lastSeenAt, this, isOnlineFlag)
        binding.tvChatStatus.text = statusText
        // Online: show "Online now" in green under the name, plus the green
        // avatar badge. Offline: show the last-seen text in the muted color.
        binding.llChatStatusRow.visibility = View.VISIBLE
        binding.vChatOnlineBadge.visibility = if (isOnline) View.VISIBLE else View.GONE
        binding.vChatStatusOnlineDot.visibility = if (isOnline) View.VISIBLE else View.GONE
        binding.tvChatStatus.setTextColor(
            ContextCompat.getColor(
                this,
                if (isOnline) R.color.toggle_active_green else R.color.chat_header_status_text
            )
        )

        // Match iOS ChatRoomView's badge offset: (RTL ? -2 : 2, 2).
        val density = resources.displayMetrics.density
        val isRtl = resources.configuration.layoutDirection == View.LAYOUT_DIRECTION_RTL
        binding.vChatOnlineBadge.translationX = (if (isRtl) -2f else 2f) * density
        binding.vChatOnlineBadge.translationY = 2f * density
    }

    private fun showChatOptionsMenu() {
        val popup = android.widget.PopupMenu(this, binding.btnChatModeration)
        val favTitle = if (conversation.isFavorite) {
            getString(R.string.chat_favorite_remove)
        } else {
            getString(R.string.chat_favorite_add)
        }
        popup.menu.add(0, 1, 0, favTitle)

        val deleteItem = popup.menu.add(0, 2, 1, getString(R.string.chat_delete))
        val redTitle = SpannableString(deleteItem.title)
        redTitle.setSpan(
            ForegroundColorSpan(ContextCompat.getColor(this, R.color.error_red)),
            0,
            redTitle.length,
            android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
        )
        deleteItem.title = redTitle

        val otherUserId = conversation.otherUser?.id
        val hasOtherUser = otherUserId != null && otherUserId != 0
        if (hasOtherUser) {
            popup.menu.add(0, 3, 2, getString(R.string.report_user))
            if (ModerationState.isBlocked(otherUserId!!)) {
                popup.menu.add(0, 4, 3, getString(R.string.unblock_user))
            } else {
                popup.menu.add(0, 5, 3, getString(R.string.block_user))
            }
        }

        popup.setOnMenuItemClickListener { item ->
            when (item.itemId) {
                1 -> {
                    val next = !conversation.isFavorite
                    lifecycleScope.launch {
                        val ok = viewModel.setFavorite(next)
                        if (ok) {
                            conversation = conversation.copy(isFavorite = next)
                            val msgRes = if (next) R.string.chat_favorite_add else R.string.chat_favorite_remove
                            this@ChatActivity.toast(msgRes)
                        } else {
                            this@ChatActivity.toast(R.string.error_generic)
                        }
                    }
                    true
                }
                2 -> {
                    confirmDeleteConversation()
                    true
                }
                3 -> {
                    if (otherUserId != null) {
                        val otherName = conversation.otherUser?.name
                        ModerationDialogs.showReportDialog(
                            this, ReportTargetType.USER, otherUserId.toString(), otherName ?: getString(R.string.user_default_name)
                        )
                    }
                    true
                }
                4 -> {
                    if (otherUserId != null) {
                        ModerationDialogs.unblock(this, otherUserId)
                    }
                    true
                }
                5 -> {
                    if (otherUserId != null) {
                        val otherName = conversation.otherUser?.name
                        ModerationDialogs.showBlockConfirm(
                            this, otherUserId, otherName, conversation.otherUser?.avatar
                        )
                    }
                    true
                }
                else -> false
            }
        }
        popup.show()
    }

    private fun confirmDeleteConversation() {
        val dialog = AlertDialog.Builder(this)
            .setTitle(getString(R.string.chat_delete_confirm_title))
            .setMessage(getString(R.string.chat_delete_confirm_body))
            .setPositiveButton(getString(R.string.chat_delete)) { _, _ ->
                lifecycleScope.launch {
                    val ok = viewModel.deleteConversation()
                    if (ok) {
                        this@ChatActivity.toast(R.string.chat_deleted_success)
                        setResult(RESULT_OK)
                        finishWithPop()
                    } else {
                        this@ChatActivity.toast(R.string.chat_delete_failed)
                    }
                }
            }
            .setNegativeButton(getString(R.string.action_cancel), null)
            .create()

        dialog.setOnShowListener {
            dialog.getButton(AlertDialog.BUTTON_POSITIVE)?.setTextColor(
                ContextCompat.getColor(this, R.color.error_red)
            )
        }
        dialog.show()
    }

    @Suppress("DEPRECATION")
    override fun onBackPressed() {
        finishWithPop()
    }

    private fun setupRecyclerView() {
        adapter = MessagesAdapter(this)
        val lm = LinearLayoutManager(this).apply { stackFromEnd = true }
        binding.rvMessages.layoutManager = lm
        binding.rvMessages.adapter = adapter

        // Scrolling near the top of the loaded history pages in the previous
        // window (GET .../messages?before=...) instead of assuming the
        // first load already had everything.
        binding.rvMessages.addOnScrollListener(object : androidx.recyclerview.widget.RecyclerView.OnScrollListener() {
            override fun onScrolled(recyclerView: androidx.recyclerview.widget.RecyclerView, dx: Int, dy: Int) {
                if (dy >= 0) return
                if (lm.findFirstVisibleItemPosition() <= 2) {
                    viewModel.loadOlderMessages()
                }
            }
        })
    }

    private fun setupSendButton() {
        // Enabled only when there is actual text and no send is in flight,
        // mirroring iOS ChatRoomView.inputBar (canSend).
        binding.etMessage.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
            override fun afterTextChanged(s: Editable?) {
                updateSendButtonState()
            }
        })

        binding.btnSend.setOnClickListener {
            val text = binding.etMessage.text.toString().trim()
            if (text.isNotEmpty()) {
                LastSentManager.recordSent(this, conversation.id, text, isRead = false)
                viewModel.sendMessage(text)
                binding.etMessage.setText("")
            }
        }
        
        // Handle keyboard send action
        binding.etMessage.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == android.view.inputmethod.EditorInfo.IME_ACTION_SEND) {
                val text = binding.etMessage.text.toString().trim()
                if (text.isNotEmpty()) {
                    LastSentManager.recordSent(this, conversation.id, text, isRead = false)
                    viewModel.sendMessage(text)
                    binding.etMessage.setText("")
                }
                true
            } else {
                false
            }
        }

        updateSendButtonState()
    }

    private fun updateSendButtonState() {
        val hasText = binding.etMessage.text.toString().isNotBlank()
        binding.btnSend.isEnabled = hasText && !isSending
    }

    private fun setupObservers() {
        viewModel.otherUserPresence.observe(this) { presence ->
            updateStatus(presence?.lastSeenAt, presence?.isOnline)
        }

        viewModel.messages.observe(this) { result ->
            when (result) {
                is Result.Loading -> showShimmer()
                is Result.Success -> {
                    hideShimmer()
                    showContent()
                    val list = result.data
                    if (list.isNotEmpty()) {
                        val lastMsg = list.last()
                        val isMyMsg = adapter.isMine(lastMsg)
                        if (isMyMsg) {
                            LastSentManager.recordSent(this@ChatActivity, conversation.id, lastMsg.text ?: "", lastMsg.isRead)
                        } else {
                            LastSentManager.recordReceived(this@ChatActivity, conversation.id, lastMsg.text ?: "")
                        }
                    }
                    // Only scroll to bottom on initial load or when a new message is appended at
                    // the end — don't yank scroll position on history prepends or tick updates.
                    val oldLastId = adapter.currentList.lastOrNull()?.id
                    val shouldScrollToBottom = oldLastId == null ||
                        (result.data.isNotEmpty() && result.data.lastOrNull()?.id != oldLastId)
                    adapter.submitList(result.data) {
                        if (shouldScrollToBottom && adapter.itemCount > 0) {
                            binding.rvMessages.scrollToPosition(adapter.itemCount - 1)
                        }
                    }
                }
                is Result.Error -> {
                    hideShimmer()
                    showError(result.message)
                }
            }
        }

        viewModel.sendResult.observe(this) { result ->
            when (result) {
                is Result.Loading -> {
                    isSending = true
                    updateSendButtonState()
                }
                is Result.Success -> {
                    isSending = false
                    updateSendButtonState()
                }
                is Result.Error -> {
                    isSending = false
                    updateSendButtonState()
                    toast(result.message)
                }
            }
        }
    }

    private fun showShimmer() {
        binding.shimmerChat.visibility = View.VISIBLE
        binding.shimmerChat.startShimmer()
        binding.rvMessages.visibility = View.GONE
        binding.layoutError.visibility = View.GONE
    }

    private fun hideShimmer() {
        binding.shimmerChat.stopShimmer()
        binding.shimmerChat.visibility = View.GONE
    }

    private fun showContent() {
        binding.rvMessages.visibility = View.VISIBLE
        binding.layoutError.visibility = View.GONE
    }

    private fun showError(message: String) {
        binding.rvMessages.visibility = View.GONE
        binding.layoutError.visibility = View.VISIBLE
        binding.tvErrorMsg.text = message
        binding.btnRetry.setOnClickListener {
            SwipeRefreshHelper.performRefreshHaptic(it)
            viewModel.loadMessages()
        }
    }
}
