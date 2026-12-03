package xyz.nekobyte.nekobox.ui

import xyz.nekobyte.nekobox.database.ProfileManager
import xyz.nekobyte.nekobox.fmt.tailcat.TailcatIngest

/**
 * Stores what the user confirmed for import. A Tailcat refusal, or a target group deleted or changed meanwhile, comes
 * only when the profiles are stored, after the confirmation's parse checks: it is shown through [explain] with its own
 * text, which never repeats an address or a key, instead of ending the launched job unreported. Null when refused.
 */
internal suspend fun <T> storeOrExplain(explain: suspend (String) -> Unit, store: suspend () -> T): T? = try {
    store()
} catch (e: TailcatIngest.Refused) {
    explain(e.message.orEmpty())
    null
} catch (e: ProfileManager.TargetGroupChanged) {
    explain(e.message.orEmpty())
    null
}
