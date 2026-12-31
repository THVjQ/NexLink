package com.nexlink.app.ui.sms

import android.app.Dialog
import android.content.ClipData
import android.content.ClipboardManager
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.res.ColorStateList
import android.media.MediaPlayer
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.MediaStore
import android.text.method.LinkMovementMethod
import android.text.util.Linkify
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.view.Window
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.RecyclerView
import com.nexlink.app.R
import com.nexlink.app.db.AudioTranscriber
import com.nexlink.app.db.CryptoStore
import com.nexlink.app.ui.NexPopup
import com.nexlink.shared.SmsMessage
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale

private sealed class Row {
    data class DateSep(val label: String) : Row()
    data class Msg(val msg: SmsMessage) : Row()
}

/**
 * How long an outgoing message may sit in the outbox before it is treated as stuck. Long enough to
 * ride out a slow carrier hand-off, short enough that the user isn't left guessing.
 */
private const val STUCK_SEND_MS = 60_000L

class BubbleAdapter(
    private val isGroup: Boolean = false,
    private val onForward: ((SmsMessage) -> Unit)? = null,
    private val onDelete: ((SmsMessage) -> Unit)? = null,
    private val onResend: ((SmsMessage) -> Unit)? = null
) : RecyclerView.Adapter<RecyclerView.ViewHolder>() {

    var isRcsConversation: Boolean = false

    private var rows = listOf<Row>()
    private var allMessages = listOf<SmsMessage>()
    private var searchQuery = ""

    // Outgoing MMS sent optimistically before content://mms is updated by the system.
    // Cleared when a real DB message appears within 10 seconds of the optimistic timestamp.
    private val optimistic = mutableListOf<SmsMessage>()

    /** Add an outgoing MMS immediately after dispatch so the user sees it as a bubble. */
    fun addOptimistic(msg: SmsMessage) {
        optimistic.add(msg)
        applyDiff(buildRows(mergeOptimistic(rows.filterIsInstance<Row.Msg>().map { it.msg })))
    }

    fun setData(msgs: List<SmsMessage>) {
        allMessages = msgs
        // Drop optimistic entries whose real DB counterpart has appeared (same mime, outgoing, ±30 s)
        optimistic.removeAll { opt ->
            msgs.any { real ->
                !real.isIncoming && real.isMms &&
                real.mimeType == opt.mimeType &&
                kotlin.math.abs(real.timestamp - opt.timestamp) < 30_000L
            }
        }
        val filtered = if (searchQuery.isBlank()) msgs else msgs.filter {
            it.body.contains(searchQuery, ignoreCase = true)
        }
        applyDiff(buildRows(mergeOptimistic(filtered)))
    }

    fun setSearchFilter(query: String) {
        searchQuery = query
        setData(allMessages)
    }

    private fun applyDiff(newRows: List<Row>) {
        val diff = DiffUtil.calculateDiff(object : DiffUtil.Callback() {
            override fun getOldListSize() = rows.size
            override fun getNewListSize() = newRows.size
            override fun areItemsTheSame(o: Int, n: Int): Boolean {
                val a = rows[o]; val b = newRows[n]
                return when {
                    a is Row.DateSep && b is Row.DateSep -> a.label == b.label
                    a is Row.Msg     && b is Row.Msg     -> a.msg.id == b.msg.id
                    else -> false
                }
            }
            override fun areContentsTheSame(o: Int, n: Int): Boolean {
                val a = rows[o]; val b = newRows[n]
                return when {
                    a is Row.DateSep && b is Row.DateSep -> a == b
                    a is Row.Msg     && b is Row.Msg     ->
                        a.msg.body == b.msg.body && a.msg.mediaUri == b.msg.mediaUri &&
                        // Send status decides whether the "Not sent · Resend" strip shows, so a
                        // row that has just failed must rebind rather than be diffed away.
                        a.msg.isFailed == b.msg.isFailed &&
                        a.msg.isPendingSend == b.msg.isPendingSend &&
                        a.msg.deliveryStatus == b.msg.deliveryStatus
                    else -> false
                }
            }
        })
        rows = newRows
        diff.dispatchUpdatesTo(this)
    }

    private fun mergeOptimistic(msgs: List<SmsMessage>): List<SmsMessage> {
        if (optimistic.isEmpty()) return msgs
        return (msgs + optimistic).sortedBy { it.timestamp }
    }

    private fun buildRows(msgs: List<SmsMessage>): List<Row> {
        val result  = mutableListOf<Row>()
        var lastDay = ""
        for (msg in msgs) {
            val day = dayLabel(msg.timestamp)
            if (day != lastDay) { result += Row.DateSep(day); lastDay = day }
            result += Row.Msg(msg)
        }
        return result
    }

    private fun dayLabel(ms: Long): String {
        val msgCal   = Calendar.getInstance().apply { timeInMillis = ms }
        val todayCal = Calendar.getInstance()
        val yesCal   = Calendar.getInstance().apply { add(Calendar.DAY_OF_YEAR, -1) }
        fun same(a: Calendar, b: Calendar) =
            a.get(Calendar.YEAR) == b.get(Calendar.YEAR) &&
            a.get(Calendar.DAY_OF_YEAR) == b.get(Calendar.DAY_OF_YEAR)
        return when {
            same(msgCal, todayCal) -> "Today"
            same(msgCal, yesCal)   -> "Yesterday"
            msgCal.get(Calendar.YEAR) == todayCal.get(Calendar.YEAR) ->
                SimpleDateFormat("d MMMM", Locale.getDefault()).format(Date(ms))
            else ->
                SimpleDateFormat("d MMMM yyyy", Locale.getDefault()).format(Date(ms))
        }
    }

    // 0=date  1=text-in  2=text-out  3=voice-in  4=voice-out  5=image/video-in  6=image/video-out
    override fun getItemViewType(pos: Int) = when (val r = rows[pos]) {
        is Row.DateSep -> 0
        is Row.Msg -> {
            val m = r.msg
            val isMedia = m.mimeType?.startsWith("image/") == true || m.mimeType?.startsWith("video/") == true
            when {
                m.isVoice  &&  m.isIncoming  -> 3
                m.isVoice  && !m.isIncoming  -> 4
                isMedia    &&  m.isIncoming  -> 5
                isMedia    && !m.isIncoming  -> 6
                m.isIncoming                 -> 1
                else                         -> 2
            }
        }
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder {
        val inf = LayoutInflater.from(parent.context)
        return when (viewType) {
            0    -> DateVH(inf.inflate(R.layout.item_date_header, parent, false))
            1    -> MsgVH(inf.inflate(R.layout.item_bubble_in, parent, false))
            2    -> MsgVH(inf.inflate(R.layout.item_bubble_out, parent, false))
            3    -> MsgVH(inf.inflate(R.layout.item_bubble_voice_in, parent, false))
            4    -> MsgVH(inf.inflate(R.layout.item_bubble_voice_out, parent, false))
            5    -> ImageVH(inf.inflate(R.layout.item_bubble_image_in, parent, false))
            else -> ImageVH(inf.inflate(R.layout.item_bubble_image_out, parent, false))
        }
    }

    override fun getItemCount() = rows.size

    inner class DateVH(v: View) : RecyclerView.ViewHolder(v) {
        val tvDate: TextView = v.findViewById(R.id.tvDate)
    }

    inner class MsgVH(v: View) : RecyclerView.ViewHolder(v) {
        val bubble:       TextView     = v.findViewById(R.id.tvBubble)
        val time:         TextView     = v.findViewById(R.id.tvTime)
        val sender:       TextView?    = v.findViewById(R.id.tvSenderName)
        val btnPlay:      ImageButton? = v.findViewById<View>(R.id.btnPlay) as? ImageButton
        val status:       ImageView?   = v.findViewById(R.id.ivStatus)
        val pcSent:       ImageView?   = v.findViewById(R.id.ivPcSent)
        val btnTranscript: TextView?   = v.findViewById(R.id.btnTranscript)
        val tvTranscript:  TextView?   = v.findViewById(R.id.tvTranscript)
        val failedRow:     View?       = v.findViewById(R.id.llFailed)
        val reactions:     TextView?   = v.findViewById(R.id.tvReactions)
        val tvFailed:      TextView?   = v.findViewById(R.id.tvFailed)
        val btnResend:     View?       = v.findViewById(R.id.btnResend)
    }

    inner class ImageVH(v: View) : RecyclerView.ViewHolder(v) {
        val image:    ImageView                    = v.findViewById(R.id.ivBubble)
        val time:     TextView                     = v.findViewById(R.id.tvTime)
        val sender:   TextView?                    = v.findViewById(R.id.tvSenderName)
        val status:   ImageView?                   = v.findViewById(R.id.ivStatus)
        val progress: android.widget.ProgressBar?  = v.findViewById(R.id.pbSending)
        val failedRow: View?                       = v.findViewById(R.id.llFailed)
        val tvFailed:  TextView?                   = v.findViewById(R.id.tvFailed)
        val btnResend: View?                       = v.findViewById(R.id.btnResend)
    }

    override fun onBindViewHolder(holder: RecyclerView.ViewHolder, pos: Int) {
        when (val r = rows[pos]) {
            is Row.DateSep -> (holder as DateVH).tvDate.text = r.label
            is Row.Msg     -> when (holder) {
                is MsgVH   -> bindMsg(holder, r.msg)
                is ImageVH -> bindImage(holder, r.msg)
                else       -> {}
            }
        }
    }

    private fun bindSender(sender: TextView?, m: SmsMessage) {
        if (sender == null) return
        if (isGroup && m.isIncoming) {
            sender.text      = m.senderName ?: m.address
            sender.visibility = View.VISIBLE
        } else {
            sender.visibility = View.GONE
        }
    }

    /**
     * An outgoing message the user needs to act on: the send itself failed (SMS TYPE=5 / MMS
     * MESSAGE_BOX=5), it is still sitting in the outbox long after a normal send would have
     * finished, or the carrier's delivery report came back negative. Optimistic rows (id < 0) are
     * still in flight, so they never count.
     */
    private fun isUnsent(m: SmsMessage): Boolean {
        if (m.isIncoming || m.id <= 0) return false
        if (m.isFailed || m.deliveryStatus == 64) return true
        // A send that stalls never reports anything at all — no failure broadcast, no delivery
        // report — so the only signal is that the row never left the outbox.
        return m.isPendingSend && System.currentTimeMillis() - m.timestamp > STUCK_SEND_MS
    }

    private fun bindStatus(iv: ImageView?, m: SmsMessage) {
        if (iv == null || m.isIncoming) { iv?.visibility = View.GONE; return }
        iv.visibility = View.VISIBLE
        // STATUS_NONE=-1  STATUS_COMPLETE=0  STATUS_PENDING=32  STATUS_FAILED=64
        val (drawable, tint) = when {
            m.id < 0               -> R.drawable.ic_status_pending   to iv.context.getColor(R.color.tick_pending)
            isUnsent(m)            -> R.drawable.ic_status_failed    to
                                      androidx.core.content.ContextCompat.getColor(iv.context, R.color.danger)
            m.deliveryStatus == 32 -> R.drawable.ic_status_pending   to iv.context.getColor(R.color.tick_pending)
            m.deliveryStatus == 0  -> R.drawable.ic_status_delivered to iv.context.getColor(R.color.tick)
            else                   -> R.drawable.ic_status_sent      to iv.context.getColor(R.color.tick)
        }
        iv.setImageResource(drawable)
        iv.imageTintList = ColorStateList.valueOf(tint)
    }

    /**
     * Shows the "Not sent · Resend" strip under a failed outgoing bubble, and fades the bubble
     * so it reads as un-sent at a glance rather than looking like every other sent message.
     */
    private fun bindFailed(row: View?, label: TextView?, btn: View?, bubble: View?, m: SmsMessage) {
        val failed = isUnsent(m)
        row?.visibility = if (failed) View.VISIBLE else View.GONE
        bubble?.alpha = if (failed) 0.55f else 1f
        if (!failed) { btn?.setOnClickListener(null); return }
        // A negative delivery report means it left the device but never arrived — say so precisely.
        label?.text = if (!m.isFailed && !m.isPendingSend && m.deliveryStatus == 64) "Not delivered"
                      else "Not sent"
        btn?.setOnClickListener { onResend?.invoke(m) }
    }

    /** Shows a small computer symbol on outgoing messages that were sent from the PC via the bridge. */
    private fun bindPcSent(iv: ImageView?, ctx: Context, m: SmsMessage) {
        if (iv == null) return
        val pc = !m.isIncoming && m.id > 0 &&
            com.nexlink.app.db.BridgePrefs.isBridgeSent(ctx, m.id)
        iv.visibility = if (pc) View.VISIBLE else View.GONE
    }

    private fun decryptBody(ctx: Context, m: SmsMessage): String {
        if (!CryptoStore.isEncrypted(m.body)) return m.body
        val key = CryptoStore.getSessionKey(ctx, m.address) ?: return "🔒 Encrypted message"
        return CryptoStore.decrypt(m.body, key) ?: "🔒 Encrypted message"
    }

    /** Set by the conversation screen: resets this chat's secure connection. */
    var onFixEncryption: (() -> Unit)? = null

    /** Reactions work in every chat; encrypted ones send them encrypted. */
    var canReact: () -> Boolean = { true }
    var onReact: ((m: SmsMessage, body: String, emoji: String?) -> Unit)? = null
    private var reactionEntries: Map<String, com.nexlink.app.db.Reactions.Entry> = emptyMap()
    private var reactionsByMsg: Map<Long, com.nexlink.app.db.Reactions.Entry> = emptyMap()

    /** Call after [setData] with this chat's reactions. */
    fun setReactions(ctx: Context, entries: Map<String, com.nexlink.app.db.Reactions.Entry>) {
        reactionEntries = entries
        val byMsg = if (entries.isEmpty()) emptyMap() else com.nexlink.app.db.Reactions.assign(entries,
            allMessages.filter { !it.isMms && !CryptoStore.isKeyExchange(it.body) }
                .map { Triple(it.id, it.timestamp, decryptBody(ctx, it)) })
        if (byMsg == reactionsByMsg) return
        reactionsByMsg = byMsg
        notifyDataSetChanged()
    }

    private fun bindReactions(tv: TextView?, m: SmsMessage) {
        tv ?: return
        val label = reactionsByMsg[m.id]?.let { com.nexlink.app.db.Reactions.label(it) }
        tv.text = label ?: ""
        tv.visibility = if (label != null) View.VISIBLE else View.GONE
    }

    private fun showReactPicker(anchor: View, m: SmsMessage, body: String) {
        val mine = com.nexlink.app.db.Reactions.mine(reactionsByMsg[m.id])
        NexPopup.show(anchor, buildList {
            com.nexlink.app.db.Reactions.CHOICES.forEach { e ->
                add(NexPopup.Item(if (e == mine) "$e  ✓" else e, 0) { onReact?.invoke(m, body, if (e == mine) null else e) })
            }
            if (mine != null) add(NexPopup.Item("Remove reaction", R.drawable.ic_clear, isDestructive = true) {
                onReact?.invoke(m, body, null)
            })
        })
    }

    private fun bindMsg(h: MsgVH, m: SmsMessage) {
        val ctx = h.itemView.context

        // An encrypted message whose key this phone didn't have. Shown in place, with the fix
        // right where the problem is — and nowhere else, so a healthy chat shows nothing extra.
        if (m.body == com.nexlink.app.receivers.UNREADABLE_MARKER) {
            val label = "🔒 Couldn't unlock this message · "
            val fix = "Fix"
            h.bubble.text = android.text.SpannableString(label + fix).apply {
                setSpan(android.text.style.UnderlineSpan(), label.length, label.length + fix.length, 0)
                setSpan(android.text.style.StyleSpan(android.graphics.Typeface.BOLD), label.length, label.length + fix.length, 0)
            }
            h.bubble.alpha = 0.75f
            h.bubble.movementMethod = null
            h.bubble.setOnClickListener { onFixEncryption?.invoke() }
            h.time.text = SimpleDateFormat("h:mm a", Locale.getDefault()).format(Date(m.timestamp))
            bindSender(h.sender, m)
            h.status?.visibility = View.GONE
            h.pcSent?.visibility = View.GONE
            h.failedRow?.visibility = View.GONE
            h.btnPlay?.visibility = View.GONE
            h.btnTranscript?.visibility = View.GONE
            h.tvTranscript?.visibility = View.GONE
            h.reactions?.visibility = View.GONE
            h.bubble.setOnLongClickListener(null)
            h.itemView.setOnLongClickListener(null)
            return
        }

        // Key exchange tokens are internal — render as a subtle system notice
        if (CryptoStore.isKeyExchange(m.body)) {
            h.bubble.text = "🔑 Encryption setup"
            h.bubble.alpha = 0.55f
            h.bubble.isClickable = false
            h.bubble.movementMethod = null
            h.time.text = SimpleDateFormat("h:mm a", Locale.getDefault()).format(Date(m.timestamp))
            bindSender(h.sender, m)
            h.status?.visibility = View.GONE
            h.pcSent?.visibility = View.GONE
            h.failedRow?.visibility = View.GONE
            h.btnPlay?.visibility = View.GONE
            h.btnTranscript?.visibility = View.GONE
            h.tvTranscript?.visibility = View.GONE
            h.reactions?.visibility = View.GONE
            h.bubble.setOnLongClickListener(null)
            h.itemView.setOnLongClickListener(null)
            return
        }

        h.bubble.alpha = 1f
        h.bubble.setOnClickListener(null)   // a recycled "Couldn't unlock" bubble left its Fix tap here
        val body = decryptBody(ctx, m)
        h.bubble.text = body
        h.time.text   = SimpleDateFormat("h:mm a", Locale.getDefault()).format(Date(m.timestamp))
        bindSender(h.sender, m)
        bindStatus(h.status, m)
        bindPcSent(h.pcSent, ctx, m)
        bindFailed(h.failedRow, h.tvFailed, h.btnResend, h.bubble, m)
        bindReactions(h.reactions, m)

        // File attachment (non-image, non-video, non-voice MMS) → tap to open
        val isFileMms = m.isMms && m.mediaUri != null && !m.isVoice &&
            m.mimeType?.startsWith("image/") == false &&
            m.mimeType?.startsWith("video/") == false
        if (isFileMms) {
            h.bubble.isClickable = true
            h.bubble.movementMethod = null
            h.bubble.setOnClickListener {
                try {
                    ctx.startActivity(Intent(Intent.ACTION_VIEW).apply {
                        setDataAndType(Uri.parse(m.mediaUri), m.mimeType ?: "*/*")
                        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                    })
                } catch (_: Exception) {
                    Toast.makeText(ctx, "No app to open this file", Toast.LENGTH_SHORT).show()
                }
            }
        } else {
            // Make URLs and email addresses clickable — MovementMethod handles link taps;
            // long-press falls through to h.itemView's listener below.
            Linkify.addLinks(h.bubble, Linkify.WEB_URLS or Linkify.EMAIL_ADDRESSES)
            // Links must contrast with the bubble background. The outgoing bubble is solid blue
            // (#0178FF) with white text, so the default blue link colour renders blue-on-blue and
            // the link is effectively invisible — force white there. Incoming bubbles are light,
            // so the accent blue is readable. (URLSpan underline keeps links identifiable.)
            h.bubble.setLinkTextColor(
                if (m.isIncoming) 0xFF0178FF.toInt() else 0xFFFFFFFF.toInt()
            )
            val spanned = h.bubble.text as? android.text.Spanned
            val hasLinks = spanned?.getSpans(0, spanned.length,
                android.text.style.URLSpan::class.java)?.isNotEmpty() == true
            if (hasLinks) {
                h.bubble.movementMethod = LinkMovementMethod.getInstance()
                h.bubble.isClickable = true
            } else {
                h.bubble.movementMethod = null
                h.bubble.isClickable = false
            }
        }

        // Long-press on both bubble and item row so it fires regardless of touch target
        val longClick = View.OnLongClickListener { showMenu(it, m, body); true }
        h.bubble.setOnLongClickListener(longClick)
        h.itemView.setOnLongClickListener(longClick)
        val voiceUri = m.mediaUri
        if (m.isVoice && voiceUri != null) {
            h.btnPlay?.setOnClickListener { btn -> playAudio(btn.context, voiceUri) }
            h.tvTranscript?.visibility = View.GONE
            h.btnTranscript?.let { btn ->
                btn.visibility = View.VISIBLE
                btn.text = if (m.isIncoming) " · Transcript" else "Transcript · "
                btn.isClickable = true
                btn.setOnClickListener { v ->
                    btn.text = if (m.isIncoming) " · …" else "… · "
                    btn.isClickable = false
                    AudioTranscriber.transcribe(v.context, voiceUri) { result ->
                        if (result != null) {
                            btn.visibility = View.GONE
                            h.tvTranscript?.text = "“$result”"
                            h.tvTranscript?.visibility = View.VISIBLE
                        } else {
                            btn.text = if (m.isIncoming) " · Transcript" else "Transcript · "
                            btn.isClickable = true
                            Toast.makeText(v.context, "Speech recognition unavailable on this device", Toast.LENGTH_SHORT).show()
                        }
                    }
                }
            }
        } else {
            h.btnTranscript?.visibility = View.GONE
            h.tvTranscript?.visibility = View.GONE
        }
    }

    private fun bindImage(h: ImageVH, m: SmsMessage) {
        h.time.text = SimpleDateFormat("h:mm a", Locale.getDefault()).format(Date(m.timestamp))
        bindSender(h.sender, m)
        bindStatus(h.status, m)
        bindFailed(h.failedRow, h.tvFailed, h.btnResend, h.image, m)
        // Show spinner while outgoing message is still being uploaded (optimistic id < 0)
        h.progress?.visibility = if (m.id < 0 && !m.isIncoming) View.VISIBLE else View.GONE
        val isVideo = m.mimeType?.startsWith("video/") == true
        if (isVideo) {
            h.image.setImageResource(android.R.drawable.ic_media_play)
            h.image.setOnClickListener { openMedia(it.context, m.mediaUri, m.mimeType) }
        } else {
            m.mediaUri?.let { uri -> loadImageAsync(h.image, uri) }
            h.image.setOnClickListener { ctx ->
                m.mediaUri?.let { showFullscreen(ctx.context, Uri.parse(it)) }
            }
        }
        // Long-press on the image itself (the click listener above makes h.image intercept all
        // touch events, so putting long-click on h.itemView would never fire)
        h.image.setOnLongClickListener { showMediaMenu(it, m); true }
        h.itemView.setOnLongClickListener { showMediaMenu(it, m); true }
    }

    private fun showFullscreen(ctx: Context, uri: Uri) {
        val dialog = Dialog(ctx, android.R.style.Theme_Black_NoTitleBar_Fullscreen)
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE)

        val iv = ImageView(ctx).apply { scaleType = ImageView.ScaleType.FIT_CENTER }

        var scaleFactor = 1f
        var lastX = 0f; var lastY = 0f
        var transX = 0f; var transY = 0f
        var bitmapReady = false

        val scaleDetector = android.view.ScaleGestureDetector(ctx,
            object : android.view.ScaleGestureDetector.SimpleOnScaleGestureListener() {
                override fun onScale(det: android.view.ScaleGestureDetector): Boolean {
                    if (!bitmapReady) return true
                    scaleFactor = (scaleFactor * det.scaleFactor).coerceIn(1f, 8f)
                    applyZoom(iv, scaleFactor, transX, transY)
                    return true
                }
            })

        iv.setOnTouchListener { _, ev ->
            scaleDetector.onTouchEvent(ev)
            when (ev.actionMasked) {
                android.view.MotionEvent.ACTION_DOWN -> { lastX = ev.rawX; lastY = ev.rawY }
                android.view.MotionEvent.ACTION_MOVE -> {
                    if (!scaleDetector.isInProgress && scaleFactor > 1f) {
                        transX += ev.rawX - lastX; transY += ev.rawY - lastY
                        applyZoom(iv, scaleFactor, transX, transY)
                    }
                    lastX = ev.rawX; lastY = ev.rawY
                }
                android.view.MotionEvent.ACTION_UP -> {
                    if (!scaleDetector.isInProgress && scaleFactor <= 1.05f) dialog.dismiss()
                }
            }
            true
        }

        dialog.setContentView(iv)
        dialog.show()

        // Load via ContentResolver so content://mms/part/… URIs work on all devices
        Thread {
            val bmp = try {
                ctx.contentResolver.openInputStream(uri)?.use {
                    android.graphics.BitmapFactory.decodeStream(it)
                }
            } catch (_: Exception) { null }
            iv.post {
                if (bmp != null) { iv.setImageBitmap(bmp); bitmapReady = true }
                else iv.setImageResource(android.R.drawable.ic_menu_gallery)
            }
        }.start()
    }

    private fun applyZoom(iv: ImageView, scale: Float, tx: Float, ty: Float) {
        val drawable = iv.drawable ?: return
        val bw = drawable.intrinsicWidth.toFloat()
        val bh = drawable.intrinsicHeight.toFloat()
        val vw = iv.width.toFloat()
        val vh = iv.height.toFloat()
        if (vw <= 0f || vh <= 0f || bw <= 0f || bh <= 0f) return

        if (scale <= 1f) {
            iv.scaleType = ImageView.ScaleType.FIT_CENTER
            return
        }

        // Reconstruct the FIT_CENTER initial matrix (scale + center the bitmap in the view)
        val fitScale = minOf(vw / bw, vh / bh)
        val fitTx    = (vw - bw * fitScale) / 2f
        val fitTy    = (vh - bh * fitScale) / 2f

        val m = android.graphics.Matrix()
        m.setScale(fitScale, fitScale)
        m.postTranslate(fitTx, fitTy)
        // Apply user zoom around view centre, then user pan
        m.postScale(scale, scale, vw / 2f, vh / 2f)
        m.postTranslate(tx, ty)

        iv.imageMatrix = m
        iv.scaleType   = ImageView.ScaleType.MATRIX
    }

    private fun showMenu(anchor: View, m: SmsMessage, displayBody: String = m.body) {
        val ctx = anchor.context
        NexPopup.show(anchor, buildList {
            if (displayBody.isNotBlank() && !m.isMms && !displayBody.startsWith("🔒") && onReact != null && canReact())
                add(NexPopup.Item("React", R.drawable.ic_emoji) { showReactPicker(anchor, m, displayBody) })
            if (displayBody.isNotBlank()) add(NexPopup.Item("Copy text", R.drawable.ic_edit) {
                com.nexlink.app.ui.ClipboardGuard.copyText(ctx, displayBody)
                Toast.makeText(ctx, "Copied", Toast.LENGTH_SHORT).show()
            })
            add(NexPopup.Item("Forward", R.drawable.ic_open_in_app) { onForward?.invoke(m) })
            add(NexPopup.Item("Delete", R.drawable.ic_delete, isDestructive = true) {
                MaterialAlertDialogBuilder(ctx)
                    .setMessage("Delete this message?")
                    .setPositiveButton("Delete") { _, _ -> onDelete?.invoke(m) }
                    .setNegativeButton("Cancel", null)
                    .show()
            })
        })
    }

    private fun showMediaMenu(anchor: View, m: SmsMessage) {
        val ctx = anchor.context
        val isVideo = m.mimeType?.startsWith("video/") == true
        NexPopup.show(anchor, buildList {
            add(NexPopup.Item("Download", R.drawable.ic_attach) { downloadMedia(ctx, m) })
            add(NexPopup.Item("Forward",  R.drawable.ic_open_in_app) { onForward?.invoke(m) })
            if (!isVideo) add(NexPopup.Item("Copy image", R.drawable.ic_edit) { copyImageToClipboard(ctx, m) })
            add(NexPopup.Item("Delete", R.drawable.ic_delete, isDestructive = true) {
                MaterialAlertDialogBuilder(ctx)
                    .setMessage("Delete this message?")
                    .setPositiveButton("Delete") { _, _ -> onDelete?.invoke(m) }
                    .setNegativeButton("Cancel", null).show()
            })
        })
    }

    private fun downloadMedia(ctx: Context, m: SmsMessage) {
        val uriStr   = m.mediaUri ?: return
        val mimeType = m.mimeType ?: "image/jpeg"
        val isVideo  = mimeType.startsWith("video/")
        val ext = when {
            mimeType.contains("jpeg") || mimeType.contains("jpg") -> "jpg"
            mimeType.contains("png")  -> "png"
            mimeType.contains("gif")  -> "gif"
            mimeType.contains("mp4")  -> "mp4"
            mimeType.contains("3gp")  -> "3gp"
            else -> mimeType.substringAfter("/").take(8)
        }
        Thread {
            try {
                val displayName = "NexLink_${System.currentTimeMillis()}.$ext"
                val collection  = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    if (isVideo) MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
                    else         MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
                } else {
                    if (isVideo) MediaStore.Video.Media.EXTERNAL_CONTENT_URI
                    else         MediaStore.Images.Media.EXTERNAL_CONTENT_URI
                }
                val cv = ContentValues().apply {
                    put(MediaStore.MediaColumns.DISPLAY_NAME, displayName)
                    put(MediaStore.MediaColumns.MIME_TYPE, mimeType)
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                        put(MediaStore.MediaColumns.RELATIVE_PATH, if (isVideo) "Movies/NexLink" else "Pictures/NexLink")
                        put(MediaStore.MediaColumns.IS_PENDING, 1)
                    }
                }
                val destUri = ctx.contentResolver.insert(collection, cv) ?: return@Thread
                ctx.contentResolver.openInputStream(Uri.parse(uriStr))?.use { input ->
                    ctx.contentResolver.openOutputStream(destUri)?.use { it.write(input.readBytes()) }
                }
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    ctx.contentResolver.update(destUri,
                        ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }, null, null)
                }
                Handler(Looper.getMainLooper()).post {
                    Toast.makeText(ctx, "Saved to ${if (isVideo) "Movies" else "Pictures"}/NexLink", Toast.LENGTH_SHORT).show()
                }
            } catch (e: Exception) {
                Handler(Looper.getMainLooper()).post {
                    Toast.makeText(ctx, "Download failed: ${e.message}", Toast.LENGTH_SHORT).show()
                }
            }
        }.start()
    }

    private fun copyImageToClipboard(ctx: Context, m: SmsMessage) {
        val uri = m.mediaUri ?: return
        try {
            val clip = ClipData.newUri(ctx.contentResolver, "Image", Uri.parse(uri))
            com.nexlink.app.ui.ClipboardGuard.copy(ctx, clip)
            Toast.makeText(ctx, "Image copied to clipboard", Toast.LENGTH_SHORT).show()
        } catch (e: Exception) {
            Toast.makeText(ctx, "Copy failed: ${e.message}", Toast.LENGTH_SHORT).show()
        }
    }

    private fun loadImageAsync(iv: ImageView, uriStr: String) {
        iv.setImageResource(android.R.drawable.ic_menu_gallery)
        val uri = Uri.parse(uriStr)
        Thread {
            try {
                val bmp = iv.context.contentResolver.openInputStream(uri)?.use {
                    android.graphics.BitmapFactory.decodeStream(it)
                }
                iv.post { if (bmp != null) iv.setImageBitmap(bmp) }
            } catch (_: Exception) {}
        }.start()
    }

    private fun openMedia(ctx: Context, uri: String?, mimeType: String?) {
        uri ?: return
        try {
            ctx.startActivity(Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(Uri.parse(uri), mimeType ?: "*/*")
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            })
        } catch (e: Exception) {
            Toast.makeText(ctx, "Cannot open: ${e.message}", Toast.LENGTH_SHORT).show()
        }
    }

    private fun playAudio(ctx: Context, uriStr: String) {
        Thread {
            try {
                val uri = Uri.parse(uriStr)
                val player = MediaPlayer()
                // content://mms/part/… URIs must go through ContentResolver, not direct URI,
                // because the MMS content provider requires a file descriptor handoff.
                if (uri.scheme == "content") {
                    val pfd = ctx.contentResolver.openFileDescriptor(uri, "r")
                    if (pfd != null) {
                        player.setDataSource(pfd.fileDescriptor)
                        pfd.close()
                    } else {
                        player.setDataSource(ctx, uri)
                    }
                } else {
                    player.setDataSource(ctx, uri)
                }
                player.setOnPreparedListener { it.start() }
                player.setOnCompletionListener { it.release() }
                player.setOnErrorListener { mp, what, extra ->
                    mp.release()
                    Handler(Looper.getMainLooper()).post {
                        Toast.makeText(ctx, "Playback error ($what/$extra)", Toast.LENGTH_SHORT).show()
                    }
                    true
                }
                player.prepare()
            } catch (e: Exception) {
                Handler(Looper.getMainLooper()).post {
                    Toast.makeText(ctx, "Cannot play audio: ${e.message}", Toast.LENGTH_SHORT).show()
                }
            }
        }.start()
    }
}
