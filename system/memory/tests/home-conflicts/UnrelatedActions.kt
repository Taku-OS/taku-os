package org.agentos.agent.home.feed

/** Only the Memory action path is present in the standalone device test. */
class DiningShareConfirmationActivity {
  companion object {
    const val CARD_ID = "cardId"
    const val SHARE_TEXT = "shareText"
    const val REQUESTED_CURSOR = "requestedCursor"
  }
}

class EmailReplyActivity {
  companion object {
    const val CARD_ID = "cardId"
    const val ACTION_ID = "actionId"
  }
}

object FeedGeneration {
  fun generate(@Suppress("UNUSED_PARAMETER") context: android.content.Context,
               @Suppress("UNUSED_PARAMETER") arg: String?): org.json.JSONObject =
    error("Generation is outside this fixture")
}
