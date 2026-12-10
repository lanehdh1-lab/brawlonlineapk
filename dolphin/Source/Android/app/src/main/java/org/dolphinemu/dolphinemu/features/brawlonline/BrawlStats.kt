// SPDX-License-Identifier: GPL-2.0-or-later

package org.dolphinemu.dolphinemu.features.brawlonline

import android.app.Application
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.platform.ViewCompositionStrategy
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.fragment.app.Fragment
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.dolphinemu.dolphinemu.ui.theme.DolphinTheme
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

/**
 * Brawl Online's tabs on Dolphin's main screen, after the game lists: Matches (the player's Ranked
 * standing and their recent matches) and Leaderboard (the Ranked ladder). The same data as the
 * desktop launcher's profile and leaderboard (GET /v1/profiles/{id}, /v1/me/matches,
 * /v1/ranked/leaderboard). Loaded when the tab is shown, again after a minute or on Refresh.
 */
enum class BrawlStatsKind { MATCHES, LEADERBOARD }

data class StatsState(
    val loading: Boolean = false,
    val error: String? = null,
    val signedIn: Boolean = true,
    val myUid: String? = null,
    val profile: PlayerProfile? = null,
    val matches: List<MatchItem> = emptyList(),
    val matchesNext: String? = null,
    val leaders: List<LeaderRow> = emptyList(),
    val leadersNext: String? = null,
    val leadersTotal: Long = 0,
)

class BrawlStatsViewModel(app: Application) : AndroidViewModel(app) {
    private val api = BrawlOnlineApi()
    private val store = BrawlOnlineStore(app)
    private val _state = MutableStateFlow(StatsState())
    val state = _state.asStateFlow()
    private var loadedAt = 0L
    private var loading = false

    /** The tab came into view: load when nothing is loaded yet or it is a minute old. */
    fun onShown(kind: BrawlStatsKind) {
        if (System.currentTimeMillis() - loadedAt > STALE_MS) load(kind, more = false)
    }

    fun load(kind: BrawlStatsKind, more: Boolean) {
        if (loading) return
        loading = true
        _state.value = _state.value.copy(loading = true, error = null)
        viewModelScope.launch {
            try {
                val next = withContext(Dispatchers.IO) { fetch(kind, more, _state.value) }
                _state.value = next.copy(loading = false, error = null)
                if (!more) loadedAt = System.currentTimeMillis()
            } catch (e: Exception) {
                _state.value = _state.value.copy(loading = false, error = e.message ?: e.javaClass.simpleName)
            } finally {
                loading = false
            }
        }
    }

    private fun fetch(kind: BrawlStatsKind, more: Boolean, now: StatsState): StatsState {
        val token = store.sessionToken
        val uid = store.userUid()
        return when (kind) {
            BrawlStatsKind.MATCHES -> {
                if (token == null) return now.copy(signedIn = false, myUid = null, profile = null, matches = emptyList())
                if (more) {
                    val page = api.matches(token, now.matchesNext)
                    now.copy(matches = now.matches + page.matches, matchesNext = page.next)
                } else {
                    val profile = uid?.let { runCatching { api.profile(it, token) }.getOrNull() }
                    val page = api.matches(token, null)
                    now.copy(signedIn = true, myUid = uid, profile = profile, matches = page.matches, matchesNext = page.next)
                }
            }
            BrawlStatsKind.LEADERBOARD -> {
                val page = api.leaderboard(if (more) now.leadersNext else null)
                now.copy(
                    myUid = uid,
                    leaders = if (more) now.leaders + page.entries else page.entries,
                    leadersNext = page.next,
                    leadersTotal = page.total,
                )
            }
        }
    }

    companion object {
        private const val STALE_MS = 60_000L
    }
}

/** The page of one Brawl Online tab (PlatformPagerAdapter puts them after the game lists). */
class BrawlStatsFragment : Fragment() {
    private lateinit var viewModel: BrawlStatsViewModel
    private val kind: BrawlStatsKind
        get() = BrawlStatsKind.entries[requireArguments().getInt(ARG_KIND)]

    override fun onCreateView(inflater: LayoutInflater, container: ViewGroup?, savedInstanceState: Bundle?): View {
        viewModel = ViewModelProvider(this)[BrawlStatsViewModel::class.java]
        return ComposeView(requireContext()).apply {
            setViewCompositionStrategy(ViewCompositionStrategy.DisposeOnViewTreeLifecycleDestroyed)
            setContent {
                DolphinTheme {
                    val state by viewModel.state.collectAsState()
                    when (kind) {
                        BrawlStatsKind.MATCHES -> MatchesPage(state, viewModel)
                        BrawlStatsKind.LEADERBOARD -> LeaderboardPage(state, viewModel)
                    }
                }
            }
        }
    }

    // The pager resumes only the tab on screen.
    override fun onResume() {
        super.onResume()
        viewModel.onShown(kind)
    }

    companion object {
        private const val ARG_KIND = "kind"

        fun newInstance(kind: BrawlStatsKind) = BrawlStatsFragment().apply {
            arguments = Bundle().apply { putInt(ARG_KIND, kind.ordinal) }
        }
    }
}

// ---- Pages ------------------------------------------------------------------------------------

private val WIN = Color(0xFF3DBE6E)
private val LOSS = Color(0xFFE5534B)

@Composable
private fun MatchesPage(state: StatsState, vm: BrawlStatsViewModel) {
    if (!state.signedIn) {
        Centered("Sign in on the Brawl Online screen to see your profile and matches.")
        return
    }
    LazyColumn(
        Modifier.fillMaxSize(),
        contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        item { state.profile?.let { ProfileCard(it) } }
        item {
            Header("Recent matches", state.loading) { vm.load(BrawlStatsKind.MATCHES, more = false) }
            state.error?.let { Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall) }
        }
        if (state.matches.isEmpty() && !state.loading && state.error == null)
            item { Text("No matches yet.", style = MaterialTheme.typography.bodyMedium) }
        if (state.matches.isNotEmpty()) item {
            Card(Modifier.fillMaxWidth(), shape = RoundedCornerShape(16.dp)) {
                Column {
                    state.matches.forEachIndexed { i, m ->
                        if (i > 0) HorizontalDivider(Modifier.padding(horizontal = 16.dp))
                        MatchRow(m, state.myUid)
                    }
                }
            }
        }
        if (state.matchesNext != null)
            item { More(state.loading) { vm.load(BrawlStatsKind.MATCHES, more = true) } }
    }
}

@Composable
private fun LeaderboardPage(state: StatsState, vm: BrawlStatsViewModel) {
    LazyColumn(
        Modifier.fillMaxSize(),
        contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        item {
            Header(
                "Ranked leaderboard" + if (state.leadersTotal > 0) " · ${"%,d".format(state.leadersTotal)} players" else "",
                state.loading,
            ) { vm.load(BrawlStatsKind.LEADERBOARD, more = false) }
            state.error?.let { Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall) }
        }
        if (state.leaders.isNotEmpty()) item {
            Card(Modifier.fillMaxWidth(), shape = RoundedCornerShape(16.dp)) {
                Column {
                    state.leaders.forEachIndexed { i, r ->
                        if (i > 0) HorizontalDivider(Modifier.padding(horizontal = 16.dp))
                        LeaderRowView(r, mine = r.uid == state.myUid)
                    }
                }
            }
        }
        if (state.leadersNext != null)
            item { More(state.loading) { vm.load(BrawlStatsKind.LEADERBOARD, more = true) } }
    }
}

// ---- Parts ------------------------------------------------------------------------------------

@Composable
private fun Centered(text: String) {
    Box(Modifier.fillMaxSize().padding(32.dp), contentAlignment = Alignment.Center) {
        Text(text, style = MaterialTheme.typography.bodyLarge, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

@Composable
private fun Header(title: String, loading: Boolean, onRefresh: () -> Unit) {
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Text(title, style = MaterialTheme.typography.titleMedium, modifier = Modifier.weight(1f))
        if (loading) CircularProgressIndicator(Modifier.padding(end = 12.dp).width(18.dp), strokeWidth = 2.dp)
        TextButton(onClick = onRefresh, enabled = !loading) { Text("Refresh") }
    }
}

@Composable
private fun More(loading: Boolean, onMore: () -> Unit) {
    OutlinedButton(onClick = onMore, enabled = !loading, modifier = Modifier.fillMaxWidth()) { Text("Show more") }
}

@Composable
private fun ProfileCard(p: PlayerProfile) {
    val r = p.ranked
    Card(
        Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(20.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.primaryContainer),
    ) {
        Column(Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(p.displayName, style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.SemiBold)
            Text(p.connectCode, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onPrimaryContainer)
            Row(Modifier.fillMaxWidth().padding(top = 12.dp), horizontalArrangement = Arrangement.SpaceBetween) {
                Stat(r.rank?.label ?: if (r.setsToPlace > 0) "Placing" else "Unranked", "Rank")
                Stat(r.rating?.let { "%.0f".format(it) } ?: "????", "Rating")
                Stat(r.position?.let { "#$it" } ?: "—", "of ${"%,d".format(r.rankedPlayers)}")
                Stat("${r.wins}–${r.losses}", "Sets W–L")
            }
            if (r.setsToPlace > 0)
                Text(
                    "${r.setsToPlace} ranked set${if (r.setsToPlace == 1) "" else "s"} left to place",
                    style = MaterialTheme.typography.bodySmall,
                    modifier = Modifier.padding(top = 8.dp),
                )
        }
    }
}

@Composable
private fun Stat(value: String, label: String) {
    Column(horizontalAlignment = Alignment.CenterHorizontally) {
        Text(value, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
        Text(label, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onPrimaryContainer)
    }
}

@Composable
private fun Pill(text: String, color: Color) {
    Text(
        text,
        style = MaterialTheme.typography.labelSmall,
        color = color,
        modifier = Modifier
            .background(color.copy(alpha = 0.15f), RoundedCornerShape(50))
            .padding(horizontal = 8.dp, vertical = 2.dp),
    )
}

@Composable
private fun MatchRow(m: MatchItem, me: String?) {
    val result = matchResult(m, me)
    Row(
        Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                Pill(modeLabel(m.mode), MaterialTheme.colorScheme.primary)
                Text(shortTime(m.createdAt), style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            Text(result.against, style = MaterialTheme.typography.bodyLarge, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        Column(horizontalAlignment = Alignment.End) {
            Text(
                result.score,
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.Bold,
                color = when (result.won) { true -> WIN; false -> LOSS; null -> MaterialTheme.colorScheme.onSurface },
            )
            result.ratingChange?.let {
                Text(it, style = MaterialTheme.typography.labelMedium, color = if (it.startsWith("+")) WIN else LOSS)
            }
        }
    }
}

@Composable
private fun LeaderRowView(r: LeaderRow, mine: Boolean) {
    Row(
        Modifier.fillMaxWidth()
            .background(if (mine) MaterialTheme.colorScheme.primaryContainer else Color.Transparent)
            .padding(horizontal = 16.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Text(
            "${r.position}",
            style = MaterialTheme.typography.titleMedium,
            fontWeight = FontWeight.Bold,
            color = if (r.position <= 3) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.width(40.dp),
        )
        Column(Modifier.weight(1f)) {
            Text(r.displayName, style = MaterialTheme.typography.bodyLarge, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(
                listOfNotNull(r.rank?.label, r.connectCode).joinToString(" · "),
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        Column(horizontalAlignment = Alignment.End) {
            Text("%.0f".format(r.rating), style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
            Text("${r.wins}–${r.losses}", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

// ---- Wording ----------------------------------------------------------------------------------

private data class MatchResult(val against: String, val score: String, val won: Boolean?, val ratingChange: String?)

private fun modeLabel(mode: String) = when (mode) {
    "ranked" -> "Ranked"
    "unranked" -> "Unranked"
    "direct" -> "Direct"
    "room" -> "Room"
    "twos" -> "2v2"
    else -> mode.replaceFirstChar { it.uppercase() }
}

/** Who the player played, the games won, and whether they won (null: undecided or even). */
private fun matchResult(m: MatchItem, me: String?): MatchResult {
    val mine = m.players.firstOrNull { it.uid == me }
    val myTeam = mine?.team
    val partners = m.players.filter { it.uid != me && myTeam != null && it.team == myTeam }
    val opponents = m.players.filter { it.uid != me && it !in partners }
    val against = buildString {
        append(if (opponents.isEmpty()) "No opponent" else "vs " + opponents.joinToString(", ") { it.displayName })
        if (partners.isNotEmpty()) append(" (with " + partners.joinToString(", ") { it.displayName } + ")")
    }
    val theirs = opponents.maxOfOrNull { it.wins }
    val inProgress = m.ranked && m.status == "ASSIGNED"
    val won = when {
        inProgress || mine == null -> null
        m.winner != null && m.mode != "twos" -> m.winner == me
        theirs == null || mine.wins == theirs -> null
        else -> mine.wins > theirs
    }
    val score = when {
        inProgress -> "Live"
        mine == null -> "—"
        theirs != null -> "${mine.wins}–$theirs"
        else -> "${mine.wins}"
    }
    val change = mine?.ratingChange?.let { if (it >= 0) "+%.0f".format(it) else "−%.0f".format(-it) }
    return MatchResult(against, score, won, change)
}

private val TIME = DateTimeFormatter.ofPattern("MMM d, h:mm a", Locale.getDefault())

private fun shortTime(iso: String): String =
    runCatching { TIME.format(Instant.parse(iso).atZone(ZoneId.systemDefault())) }.getOrDefault(iso)
