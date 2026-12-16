// SPDX-License-Identifier: GPL-2.0-or-later

package org.dolphinemu.dolphinemu.features.input.model

import org.dolphinemu.dolphinemu.features.input.model.GccVirtualPads.WiiType

/**
 * The kind of controller which suits each Wii game best. The games are identified by the first three
 * characters of their ID, which don't depend on the region.
 */
object WiiGameControllers {
    fun forGame(gameId: String): WiiType = when {
        gameId.take(3) in SIDEWAYS -> WiiType.SIDEWAYS
        gameId.take(3) in REMOTE -> WiiType.REMOTE
        gameId.isNotEmpty() && gameId[0] in VIRTUAL_CONSOLE -> WiiType.CLASSIC
        else -> WiiType.NUNCHUK
    }

    // C64, Neo Geo and arcade, NES, SNES, Master System, Mega Drive, Nintendo 64, PC Engine. Some of
    // these can only be played with the Classic Controller, and none of them uses the Nunchuk.
    private const val VIRTUAL_CONSOLE = "CEFJLMNPQ"

    // Games which are played, or can be played, with the Wii Remote held horizontally.
    private val SIDEWAYS =
        (
            "R3O R7P R8P REX RK5 RSR RWL RX3 S72 SF8 SMN SUK SVM W8C WBL WCV WR9 WRU WRX " +
            "WSN WWR"
            ).split(' ').toSet()

    // Games which can't be played with the Nunchuk, according to GameTDB (https://www.gametdb.com).
    private val REMOTE =
        (
            "DD2 DFN R2F R2Q R55 R58 R59 R6X R7F R8K R9K R9N RDL RDQ REF RFM RIV RJG RJQ " +
            "RJT RK3 ROK RP2 RQE RQI RRM RTY RW5 RWG RXJ RXK S2C S2V S75 S7D S7J S7S SAH " +
            "SAW SDD SDG SDI SES SEU SEV SF7 SGN SGU SHB SJT SL4 SLJ SLW SMP SNT SNZ SQT " +
            "SQU SRV SS3 SS4 SSS SUP SV6 SX2 SXA SY7 SY8 W2F W2K W2L W2M W2P W3F W72 W73 " +
            "W74 W7I WA2 WAB WAY WB2 WB3 WBR WBX WBY WBZ WDK WDV WED WF2 WFH WFL WFQ WFR " +
            "WG4 WGP WGS WGV WHX WJC WJF WKC WKJ WLZ WMG WNG WOL WPW WR5 WRI WRY WSW WTE " +
            "WTI WTK WU2 WU3 WU4 WUI WUN WW2 WW3 WWI WX2 WX3 WX4 WXI WYI WZG XH2 XH5 XH9 " +
            "XHA XHI XHM XHO XHX XI2 XIA XIQ XIR XIZ XJD XJF XJG XJI XJS"
            ).split(' ').toSet()
}
