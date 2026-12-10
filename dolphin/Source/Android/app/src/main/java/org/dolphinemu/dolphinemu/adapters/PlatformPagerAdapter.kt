// SPDX-License-Identifier: GPL-2.0-or-later

package org.dolphinemu.dolphinemu.adapters

import androidx.fragment.app.Fragment
import androidx.fragment.app.FragmentManager
import androidx.fragment.app.FragmentPagerAdapter
import androidx.swiperefreshlayout.widget.SwipeRefreshLayout.OnRefreshListener
import org.dolphinemu.dolphinemu.R
import org.dolphinemu.dolphinemu.features.brawlonline.BrawlStatsFragment
import org.dolphinemu.dolphinemu.features.brawlonline.BrawlStatsKind
import org.dolphinemu.dolphinemu.ui.platform.PlatformGamesFragment
import org.dolphinemu.dolphinemu.ui.platform.PlatformTab

class PlatformPagerAdapter(
    fm: FragmentManager,
    private val onRefreshListener: OnRefreshListener
) : FragmentPagerAdapter(fm, BEHAVIOR_RESUME_ONLY_CURRENT_FRAGMENT) {
    override fun getItem(position: Int): Fragment {
        // Brawl Online's tabs, after the game lists.
        when (position) {
            MATCHES_TAB -> return BrawlStatsFragment.newInstance(BrawlStatsKind.MATCHES)
            LEADERBOARD_TAB -> return BrawlStatsFragment.newInstance(BrawlStatsKind.LEADERBOARD)
        }
        val platformTab = PlatformTab.fromPosition(position)
        val fragment = PlatformGamesFragment.newInstance(platformTab)
        fragment.setOnRefreshListener(onRefreshListener)
        return fragment
    }

    override fun getCount(): Int = TAB_ICONS.size

    companion object {
        @JvmField
        val TAB_ICONS = intArrayOf(
            R.drawable.ic_gamecube,
            R.drawable.ic_wii,
            R.drawable.ic_folder,
            R.drawable.ic_brawl_matches,
            R.drawable.ic_brawl_leaderboard,
        )

        /** Brawl Online's Matches and Leaderboard tabs (not game lists). */
        const val MATCHES_TAB = 3
        const val LEADERBOARD_TAB = 4

        fun isGameList(position: Int) = position < MATCHES_TAB
    }
}
