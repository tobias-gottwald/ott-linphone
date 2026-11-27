/*
 * Copyright (c) 2026 OTT Hoeren
 *
 * This file is part of the OTT softphone app, based on linphone-android
 * (see https://www.linphone.org).
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 *
 * This program is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License
 * along with this program. If not, see <http://www.gnu.org/licenses/>.
 */
package org.linphone.ott

import io.mockk.MockKAnnotations
import io.mockk.Runs
import io.mockk.every
import io.mockk.impl.annotations.MockK
import io.mockk.just
import io.mockk.mockk
import io.mockk.mockkStatic
import io.mockk.unmockkAll
import io.mockk.verify
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import org.linphone.core.Core
import org.linphone.core.Friend
import org.linphone.core.FriendList
import org.linphone.core.Vcard
import org.linphone.core.tools.Log

class OttCardDavProvisioningTest {

    @MockK(relaxed = true)
    private lateinit var core: Core

    @Before
    fun setUp() {
        MockKAnnotations.init(this)

        mockkStatic(Log::class)
        every { Log.i(*anyVararg()) } just Runs
        every { Log.w(*anyVararg()) } just Runs
    }

    @After
    fun tearDown() {
        unmockkAll()
    }

    private fun friendList(type: FriendList.Type, vararg friends: Friend): FriendList {
        val list = mockk<FriendList>(relaxed = true)
        every { list.type } returns type
        every { list.friends } returns arrayOf(*friends)
        return list
    }

    private fun friend(vcard: Vcard?): Friend {
        val result = mockk<Friend>(relaxed = true)
        every { result.vcard } returns vcard
        return result
    }

    @Test
    fun `friends without a loadable vCard are removed from every CardDAV list`() {
        val brokenIntern = friend(null)
        val validIntern = friend(mockk<Vcard>())
        val brokenExtern = friend(null)
        val intern = friendList(FriendList.Type.CardDAV, brokenIntern, validIntern)
        val extern = friendList(FriendList.Type.CardDAV, brokenExtern)
        every { core.friendsLists } returns arrayOf(intern, extern)

        val removed = OttCardDavProvisioning.removeFriendsWithoutVcard(core)

        assertEquals(2, removed)
        verify(exactly = 1) { intern.removeFriend(brokenIntern) }
        verify(exactly = 0) { intern.removeFriend(validIntern) }
        verify(exactly = 1) { extern.removeFriend(brokenExtern) }
    }

    @Test
    fun `non CardDAV lists are left alone`() {
        // Native address-book contacts may legitimately have no vCard
        val nativeFriend = friend(null)
        val native = friendList(FriendList.Type.Default, nativeFriend)
        every { core.friendsLists } returns arrayOf(native)

        assertEquals(0, OttCardDavProvisioning.removeFriendsWithoutVcard(core))

        verify(exactly = 0) { native.removeFriend(any()) }
    }
}
