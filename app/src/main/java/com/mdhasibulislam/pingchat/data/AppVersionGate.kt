package com.mdhasibulislam.pingchat.data

import com.mdhasibulislam.pingchat.BuildConfig
import io.github.jan.supabase.postgrest.from
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.coroutines.CancellationException

/**
 * R1 version gate (v3.2.8): minimum-version force update, so builds
 * 3.2.5 and older (which still use the insecure calls:<userId> signaling
 * and predate the security fixes) stop working. This MUST be in place
 * before Realtime "Allow public access" is turned OFF in the dashboard.
 *
 * Server side (run once, separate from the app build):
 *   create table if not exists public.pingchat_app_config (
 *     key text primary key,
 *     value text not null
 *   );
 *   insert into public.pingchat_app_config (key, value)
 *     values ('min_version_code', '29'), ('update_url', '<APKPure / download link>')
 *     on conflict (key) do update set value = excluded.value;
 *   -- public read: the minimum version + download link are not secrets.
 *   alter table public.pingchat_app_config enable row level security;
 *   create policy "app config is public" on public.pingchat_app_config
 *     for select using (true);
 *
 * Recommended min_version_code is 29 (3.2.7): it also blocks 3.2.6,
 * whose People tab is broken (empty list). 28 is the absolute minimum
 * (blocks <= 3.2.5, the last version without `from` on call signals).
 *
 * The UPDATE URL is read from the server row on purpose — no APKPure
 * store page exists yet for com.mdhasibulislam.pingchat (the public
 * listing is not live/indexed; only unrelated apps named "PingChat"
 * show up in search), so hardcoding a guessed URL would send users to
 * the wrong app. When the update_url row is empty, the update screen
 * shows no button and tells the user to get the new version from
 * Hasibul instead.
 *
 * FAIL-OPEN by design: any failure (table missing, row missing, RLS,
 * offline, bad value) means "not blocked". A broken gate must never
 * lock every user out of the app — the gate only bites when the server
 * positively says this build is too old.
 */
object AppVersionGate {

    data class GateResult(
        val blocked: Boolean,
        val minVersionCode: Int,
        val updateUrl: String?
    )

    @Serializable
    private data class AppConfigRow(
        @SerialName("key") val key: String = "",
        @SerialName("value") val value: String = ""
    )

    suspend fun check(): GateResult {
        return try {
            val rows = Supabase.client.from("pingchat_app_config").select().decodeList<AppConfigRow>()
            val minVersion = rows.firstOrNull { it.key == "min_version_code" }
                ?.value?.toIntOrNull() ?: 0
            val updateUrl = rows.firstOrNull { it.key == "update_url" }
                ?.value?.takeIf { it.isNotBlank() }
            GateResult(
                blocked = minVersion > 0 && BuildConfig.VERSION_CODE < minVersion,
                minVersionCode = minVersion,
                updateUrl = updateUrl
            )
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            // Fail open (see KDoc): a gate that cannot be read never blocks.
            GateResult(blocked = false, minVersionCode = 0, updateUrl = null)
        }
    }
}
