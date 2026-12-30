package com.nexlink.app.ui.sms

import android.content.Context
import com.nexlink.app.db.BlockStore
import com.nexlink.app.db.GroupNameStore
import com.nexlink.app.db.PinStore
import com.nexlink.app.db.ReplacedThreadStore
import com.nexlink.shared.Conversation

/** What the chat list shows and in which order — the same on the main page and when sharing. */
object ChatList {

    /** Drops blocked numbers, and groups replaced by a membership change until someone posts again. */
    fun visible(ctx: Context, all: List<Conversation>): List<Conversation> {
        val blocked = BlockStore.blockedSet(ctx)
        return all.filter { conv ->
            !blocked.contains(conv.address.replace("\\s".toRegex(), "")) &&
                !ReplacedThreadStore.isHidden(ctx, conv.threadId, conv.timestamp)
        }
    }

    /** Pinned first, then newest first, with custom group names filled in. */
    fun arranged(ctx: Context, list: List<Conversation>): List<Conversation> {
        val pinned = PinStore.pinnedSet(ctx)
        return list.sortedWith(compareByDescending<Conversation> {
            it.threadId.toString() in pinned
        }.thenByDescending { it.timestamp }).map { conv ->
            // A broadcast keeps its own name, even if a group has the same members.
            val custom = if (conv.threadId < 0) null else GroupNameStore.getName(ctx, conv.participants)
            if (custom != null) conv.copy(contactName = custom) else conv
        }
    }
}
