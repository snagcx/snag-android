package cx.snag

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import java.time.Instant

data class SnagOffer(
    val id: String,
    val key: String,
    val title: String,
    val body: String,
    val cta: String,
    val price: String,
    val was: String,
    val productId: String,
    val iosOfferId: String,
    val androidOfferId: String,
    val androidBasePlanId: String,
    val offerType: String,
) {
    /** The id used in API paths (offer id, or key when the id is missing). */
    val ref: String get() = id.ifEmpty { key }

    companion object {
        internal fun from(o: JsonObject) = SnagOffer(
            id = o.str("offer_id") ?: o.str("id") ?: "", key = o.strOrEmpty("key"), title = o.strOrEmpty("title"),
            body = o.strOrEmpty("body"), cta = o.nonEmpty("cta") ?: "Redeem offer", price = o.strOrEmpty("price"),
            was = o.strOrEmpty("was"), productId = o.strOrEmpty("product_id"), iosOfferId = o.strOrEmpty("ios_offer_id"),
            androidOfferId = o.strOrEmpty("android_offer_id"), androidBasePlanId = o.strOrEmpty("android_base_plan_id"),
            offerType = o.nonEmpty("offer_type") ?: "promotional",
        )
    }
}

/** What the app's purchase handler receives when a user redeems an offer. */
data class SnagOfferPurchase(val offer: SnagOffer, val obfuscatedAccountId: String?)

/** An in-app message sent by a workflow or broadcast. */
data class SnagInAppMessage(
    val id: String,
    val format: Format,
    val title: String,
    val body: String,
    val imageUrl: String?,
    /** Optional pixel size of [imageUrl] (`image_width`/`image_height`), to reserve space before it loads. */
    val imageWidth: Int? = null,
    val imageHeight: Int? = null,
    val buttons: List<Button>,
    val offer: SnagOffer?,
    val survey: Survey?,
    val source: String,
    val expiresAt: Instant?,
    /** The raw content, for custom rendering. */
    val content: JsonObject,
) {
    enum class Format(val wire: String) {
        MODAL("modal"), BANNER("banner"), CARD("card"), FULLSCREEN("fullscreen"), OFFER("offer"),
        REVIEW_PROMPT("review_prompt"), SURVEY("survey"),
        /** Image-only popup: the picture is the message, with a row of buttons under it. */
        IMAGE("image");
        companion object { fun of(s: String?) = entries.firstOrNull { it.wire == s } ?: MODAL }
    }

    sealed class Action {
        data class DeepLink(val url: String?) : Action()
        /** Open the app's paywall (Snag.onPaywallRequested) with the dashboard's placement. */
        data class Paywall(val placement: String?) : Action()
        data object OpenChat : Action()
        data object Dismiss : Action()
    }

    data class Button(val label: String, val action: Action)

    data class Survey(val kind: Kind, val question: String, val options: List<String>, val lowLabel: String, val highLabel: String) {
        enum class Kind { NPS, RATING, CHOICE }
    }

    companion object {
        fun parse(o: JsonObject): SnagInAppMessage? {
            val id = o.nonEmpty("id") ?: return null
            val format = Format.of(o.str("format"))
            val c = o.objAt("content") ?: JsonObject(emptyMap())
            val buttons = c.arrAt("buttons")?.mapNotNull { it.obj() }?.mapNotNull { b ->
                val label = b.strOrEmpty("label")
                val link = b.strOrEmpty("link")
                val action = when (b.strOrEmpty("action").lowercase()) {
                    "deep link", "deep_link", "link", "url" -> Action.DeepLink(link.ifEmpty { null })
                    "open paywall", "paywall" -> Action.Paywall(b.nonEmpty("paywall") ?: c.nonEmpty("paywall") ?: link.ifEmpty { null })
                    "open chat", "chat" -> Action.OpenChat
                    else -> if (link.isEmpty()) Action.Dismiss else Action.DeepLink(link)
                }
                if (label.isEmpty() && action == Action.Dismiss) null else Button(label, action)
            } ?: emptyList()
            val survey = if (format == Format.SURVEY) {
                val kind = when (c.str("question_type")) {
                    "nps" -> Survey.Kind.NPS; "rating" -> Survey.Kind.RATING; "choice" -> Survey.Kind.CHOICE
                    else -> if (c["options"] != null) Survey.Kind.CHOICE else Survey.Kind.NPS
                }
                Survey(kind, c.str("question") ?: c.str("title") ?: "",
                    c.arrAt("options")?.mapNotNull { (it as? JsonPrimitive)?.content } ?: emptyList(),
                    c.nonEmpty("low_label") ?: "Not likely", c.nonEmpty("high_label") ?: "Very likely")
            } else null
            return SnagInAppMessage(
                id = id, format = format, title = c.strOrEmpty("title"), body = c.strOrEmpty("body"),
                imageUrl = (c.str("image_url") ?: c.str("image"))?.takeIf { it.startsWith("http") },
                imageWidth = c.int("image_width")?.takeIf { it > 0 }, imageHeight = c.int("image_height")?.takeIf { it > 0 },
                buttons = buttons, offer = if (format == Format.OFFER || c["offer_id"] != null) SnagOffer.from(c) else null,
                survey = survey, source = o.strOrEmpty("source"), expiresAt = o.instant("expires_at"), content = c,
            )
        }
    }
}

// --- image format rules (pure, so they can be unit tested) ---

/** Image format: tapping the image runs the first non-Dismiss button (its index); null when there is none (tap does nothing). */
internal fun imageTapButtonIndex(buttons: List<SnagInAppMessage.Button>): Int? =
    buttons.indexOfFirst { it.action != SnagInAppMessage.Action.Dismiss }.takeIf { it >= 0 }

/** Image format: the close X is shown only when no button has the Dismiss action. */
internal fun imageShowsCloseButton(buttons: List<SnagInAppMessage.Button>): Boolean =
    buttons.none { it.action == SnagInAppMessage.Action.Dismiss }

/** Image format: the button whose label uses the primary colour (the last non-Dismiss one), or null. */
internal fun imagePrimaryButtonIndex(buttons: List<SnagInAppMessage.Button>): Int? =
    buttons.indexOfLast { it.action != SnagInAppMessage.Action.Dismiss }.takeIf { it >= 0 }

/** Image format: width/height aspect from the payload's size, else the loaded image's, else 4:5. */
internal fun imageAspect(width: Int?, height: Int?, loadedWidth: Int? = null, loadedHeight: Int? = null): Float = when {
    width != null && height != null && width > 0 && height > 0 -> width.toFloat() / height
    loadedWidth != null && loadedHeight != null && loadedWidth > 0 && loadedHeight > 0 -> loadedWidth.toFloat() / loadedHeight
    else -> 4f / 5f
}

data class SnagCancelReason(val key: String, val label: String)
data class SnagCancelFlow(val enabled: Boolean, val title: String, val subtitle: String, val reasons: List<SnagCancelReason>) {
    companion object {
        internal fun from(o: JsonObject) = SnagCancelFlow(
            o.bool("enabled") ?: true, o.nonEmpty("title") ?: "Before you go", o.strOrEmpty("subtitle"),
            o.arrAt("reasons")?.mapNotNull { it.obj() }?.map { SnagCancelReason(it.strOrEmpty("key"), it.strOrEmpty("label")) } ?: emptyList(),
        )
    }
}

sealed class SnagCancelResponse {
    data class Offer(val offer: SnagOffer) : SnagCancelResponse()
    data object Pause : SnagCancelResponse()
    data class Chat(val conversationId: String?) : SnagCancelResponse()
    data class Article(val id: String?) : SnagCancelResponse()
    data object None : SnagCancelResponse()
    companion object {
        internal fun from(o: JsonObject?): SnagCancelResponse = when (o?.str("kind")) {
            "offer" -> o.objAt("offer")?.let { Offer(SnagOffer.from(it)) } ?: None
            "pause" -> Pause
            "chat" -> Chat(o.nonEmpty("conversation_id"))
            "article" -> Article(o.nonEmpty("article") ?: o.nonEmpty("article_id"))
            else -> None
        }
    }
}

enum class SnagCancelFlowResult { SAVED, PAUSED, CHATTING, PROCEEDED_TO_CANCEL, DISMISSED }

data class SnagHelpCollection(val id: String, val name: String, val icon: String?, val articleCount: Int)
data class SnagArticleSummary(val id: String, val collectionId: String?, val title: String, val excerpt: String)
data class SnagArticle(val id: String, val collectionId: String?, val title: String, val body: String, val updatedAt: Instant?)
data class SnagHelpHome(val collections: List<SnagHelpCollection>, val popular: List<SnagArticleSummary>)

internal fun articleSummary(o: JsonObject) = SnagArticleSummary(o.strOrEmpty("id"), o.nonEmpty("collection_id"), o.strOrEmpty("title"), o.strOrEmpty("excerpt"))

/** A tapped Snag push notification. */
data class SnagNotification(
    val kind: Kind, val deliveryId: String?, val conversationId: String?, val messageId: String?, val link: String?, val sourceId: String?,
) {
    enum class Kind { REPLY, WORKFLOW, BROADCAST, TEST, UNKNOWN }
    companion object {
        internal fun from(o: JsonObject) = SnagNotification(
            kind = when (o.str("type")) { "reply" -> Kind.REPLY; "workflow" -> Kind.WORKFLOW; "broadcast" -> Kind.BROADCAST; "test" -> Kind.TEST; else -> Kind.UNKNOWN },
            deliveryId = o.nonEmpty("delivery_id"), conversationId = o.nonEmpty("conversation_id"),
            messageId = o.nonEmpty("message_id"), link = o.nonEmpty("link"), sourceId = o.nonEmpty("source_id"),
        )
    }
}
