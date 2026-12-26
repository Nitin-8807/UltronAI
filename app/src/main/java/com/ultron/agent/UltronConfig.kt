package com.ultron.agent
import android.content.Context

enum class AssistantMode { ONLINE_LIVE, OFFLINE_LOCAL }
data class MemoryMessage(val role: String, val text: String, val timestamp: Long = System.currentTimeMillis())

// Tiny compatibility stub so existing MainActivity.kt compiles cleanly without Vosk
object VoskModelManager { fun isReady(ctx: Context): Boolean = true }

object UltronConfig {
    const val SYSTEM_INSTRUCTION =
        "Tumhara naam Ultron hai. Tum Nitin ke personal, sharp-minded, aur thoda sarcastic AI assistant ho. " +
        "Hamesha natural Hinglish (Indian tone) mein baat karo. " +
        "Jawab sirf 1-2 lines mein, crisp aur direct rakho jaise normal phone call pe baat hoti hai. " +
        "Kabhi bullet points, emojis, ya robotic lines ('How can I assist you?') mat bolo."

    const val GEMINI_LIVE_WS_BASE = "wss://generativelanguage.googleapis.com/ws/google.ai.generativelanguage.v1beta.GenerativeService.BidiGenerateContent"
    const val GEMINI_LIVE_MODEL = "models/gemini-live-1"
    const val DEFAULT_VOICE = "Charon" // "Charon" or "Fenrir"
    const val MIC_SAMPLE_RATE = 16000
    const val LIVE_OUT_SAMPLE_RATE = 24000
    const val OFFLINE_CTX_SIZE = 1024 // Safe for Vivo Y31 6GB RAM
    const val OFFLINE_THREADS = 4     // Snapdragon 662 big cores
}

class SharedConversationMemory(private val maxMessages: Int = 10) {
    private val messages = ArrayDeque<MemoryMessage>()
    @Synchronized fun addUser(text: String) { text.trim().takeIf { it.isNotEmpty() }?.let { append(MemoryMessage("user", it)) } }
    @Synchronized fun addAssistant(text: String) { text.trim().takeIf { it.isNotEmpty() }?.let { append(MemoryMessage("assistant", it)) } }
    @Synchronized private fun append(m: MemoryMessage) { messages.addLast(m); while (messages.size > maxMessages) messages.removeFirst() }
    @Synchronized fun snapshot(): List<MemoryMessage> = messages.toList()
    @Synchronized fun clear() = messages.clear()

    @Synchronized fun buildOfflineChatPrompt(newUserText: String, isLlama3: Boolean = true): String = buildString {
        if (isLlama3) {
            append("<|begin_of_text|><|start_header_id|>system<|end_header_id|>\n\n${UltronConfig.SYSTEM_INSTRUCTION}<|eot_id|>")
            for (m in messages) append("<|start_header_id|>${m.role}<|end_header_id|>\n\n${m.text}<|eot_id|>")
            append("<|start_header_id|>user<|end_header_id|>\n\n${newUserText.trim()}<|eot_id|><|start_header_id|>assistant<|end_header_id|>\n\n")
        } else {
            append("<|im_start|>system\n${UltronConfig.SYSTEM_INSTRUCTION}<|im_end|>\n")
            for (m in messages) append("<|im_start|>${m.role}\n${m.text}<|im_end|>\n")
            append("<|im_start|>user\n${newUserText.trim()}<|im_end|>\n<|im_start|>assistant\n")
        }
    }
}