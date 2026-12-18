package com.dynamicworld.sms.ui

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.dynamicworld.sms.contacts.SystemContact
import com.dynamicworld.sms.contacts.SystemContactsRepository
import com.dynamicworld.sms.database.SmsDatabase
import com.dynamicworld.sms.database.entities.Message
import com.dynamicworld.sms.database.entities.ConversationProfile
import com.dynamicworld.sms.domain.ConversationProfileService
import com.dynamicworld.sms.domain.MessagingDomainService
import com.dynamicworld.sms.domain.ConversationAddressPolicy
import com.dynamicworld.sms.domain.SendMessageRequest
import com.dynamicworld.systemstate.AndroidSystemState
import com.dynamicworld.systemstate.AndroidSystemStateReader
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.UUID

data class OutboundMessageResult(
    val messageId: String,
    val status: String,
    val failureReason: String,
)

class SmsViewModel(
    application: Application,
    private val database: SmsDatabase
) : AndroidViewModel(application) {
    // Conversation list = latest message per thread.
    private val _threadHeads = MutableStateFlow<List<Message>>(emptyList())
    val threadHeads: StateFlow<List<Message>> = _threadHeads.asStateFlow()
    val allMessages: Flow<List<Message>> = database.messageDao().getAllFlow()
    val conversationProfiles: Flow<List<ConversationProfile>> =
        database.conversationProfileDao().getAllFlow()

    private val contactsRepository = SystemContactsRepository(application)
    private val _contacts = MutableStateFlow<List<SystemContact>>(emptyList())
    val contacts: StateFlow<List<SystemContact>> = _contacts.asStateFlow()
    private val contactsObserver = contactsRepository.observe { refreshContacts() }

    private val systemStateReader = AndroidSystemStateReader(application).start()
    val systemState: StateFlow<AndroidSystemState> = systemStateReader.state

    private val domainService = MessagingDomainService(application.applicationContext, database)
    private val profileService = ConversationProfileService(application.applicationContext, database)

    init {
        loadThreadHeads()
        refreshContacts()
    }

    override fun onCleared() {
        super.onCleared()
        contactsObserver.close()
        systemStateReader.close()
    }

    private fun loadThreadHeads() {
        viewModelScope.launch {
            database.messageDao().getThreadHeadsFlow().collect { _threadHeads.value = it }
        }
    }

    fun refreshContacts() {
        viewModelScope.launch {
            _contacts.value = withContext(Dispatchers.IO) { contactsRepository.listContacts() }
        }
    }

    fun threadMessages(threadId: String): StateFlow<List<Message>> {
        val flow = MutableStateFlow<List<Message>>(emptyList())
        viewModelScope.launch {
            database.messageDao().getByThreadFlow(threadId).collect { flow.value = it }
        }
        return flow.asStateFlow()
    }

    fun conversationProfile(threadId: String): StateFlow<ConversationProfile?> {
        val flow = MutableStateFlow<ConversationProfile?>(null)
        viewModelScope.launch {
            database.conversationProfileDao().getByThreadFlow(threadId).collect { flow.value = it }
        }
        return flow.asStateFlow()
    }

    fun contactFor(address: String): SystemContact? =
        _contacts.value.firstOrNull { it.matches(address) }

    suspend fun displayNameFor(address: String): String = withContext(Dispatchers.IO) {
        contactsRepository.findByPhone(address)?.displayName ?: address
    }

    suspend fun addContact(displayName: String, address: String): Boolean {
        val created = withContext(Dispatchers.IO) {
            contactsRepository.createContact(displayName, address)
        }
        if (created) refreshContacts()
        return created
    }

    fun canonicalConversationAddress(addresses: List<String>): String =
        ConversationAddressPolicy.canonicalAddress(addresses)

    fun conversationThreadId(phone: String): String = ConversationAddressPolicy.threadKey(phone)

    suspend fun markThreadRead(threadId: String) {
        database.messageDao().markThreadRead(threadId)
    }

    /** GUI send path: insert a sent message, ensure handle, audit, emit committed effect. */
    suspend fun sendMessage(
        threadId: String,
        address: String,
        body: String,
        entityReference: String = "",
    ): OutboundMessageResult {
        val receipt = domainService.sendMessage(
            request = SendMessageRequest(
                address = address,
                body = body,
                threadId = threadId,
                entityReference = entityReference,
            ),
            operationId = "gui_send_${UUID.randomUUID()}",
            actor = "gui",
        )
        return OutboundMessageResult(
            messageId = receipt.messageId,
            status = receipt.status,
            failureReason = receipt.failureReason,
        )
    }

    suspend fun renameGroup(threadId: String, title: String): Boolean =
        profileService.renameGroup(threadId, title) != null

    suspend fun addGroupParticipant(threadId: String, address: String): Boolean =
        profileService.addParticipant(threadId, address) != null

    suspend fun removeGroupParticipant(threadId: String, address: String): Boolean =
        profileService.removeParticipant(threadId, address) != null

    suspend fun retryMessage(messageId: String): OutboundMessageResult? {
        val receipt = domainService.retryMessage(
            messageId = messageId,
            operationId = "gui_retry_${UUID.randomUUID()}",
            actor = "gui_retry",
        ) ?: return null
        return OutboundMessageResult(
            messageId = messageId,
            status = receipt.status,
            failureReason = receipt.failureReason,
        )
    }

    /**
     * Use a point-in-time framework read for a user action. The live state flow
     * is intentionally used for rendering, but it can lag a just-restored
     * network callback by one frame and make the first visible retry flaky.
     */

}
