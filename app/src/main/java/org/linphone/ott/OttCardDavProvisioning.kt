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

import androidx.annotation.WorkerThread
import org.linphone.core.Config
import org.linphone.core.Core
import org.linphone.core.Factory
import org.linphone.core.FriendList
import org.linphone.core.tools.Log

/**
 * Creates (or re-synchronizes) the OTT "Intern" and "Extern" CardDAV friend lists
 * from the [ott] section of the (remote) provisioning configuration.
 *
 * Idempotent: friend lists are matched by exact CardDAV URI, an already existing
 * list is only re-synchronized (its display name is always reset to the canonical
 * tier name), never re-created. CardDAV credentials (realm/username) are rotated
 * on every apply so a password change in the provisioning takes effect. The set
 * of provisioned URIs is persisted in the [ott_managed] configuration section
 * (key [OttCardDavProvisioning.CONFIG_FRIEND_LIST_URIS_KEY]) and friend lists
 * recorded there but no longer configured are removed - lists not provisioned by
 * this app are never touched. The identity of the provisioned CardDAV auth info
 * is persisted next to them (key
 * [OttCardDavProvisioning.CONFIG_MANAGED_AUTH_KEY]) so full deprovisioning can
 * remove exactly that auth info and nothing else.
 *
 * When the [ott] section is missing entirely the configuration is considered
 * stock and nothing at all is touched (log only). When the section exists but
 * both CardDAV URLs are empty, every previously provisioned friend list and the
 * provisioned CardDAV auth info are removed (full deprovisioning) and no new
 * list is created.
 */
object OttCardDavProvisioning {
    private const val TAG = "[OTT CardDAV Provisioning]"

    private const val CONFIG_SECTION = "ott"
    private const val CONFIG_INTERN_URL_KEY = "carddav_intern_url"
    private const val CONFIG_EXTERN_URL_KEY = "carddav_extern_url"
    private const val CONFIG_USERNAME_KEY = "carddav_username"
    private const val CONFIG_PASSWORD_KEY = "carddav_password"
    private const val CONFIG_REALM_KEY = "carddav_realm"

    private const val CONFIG_MANAGED_SECTION = "ott_managed"
    private const val CONFIG_FRIEND_LIST_URIS_KEY = "friend_list_uris"

    /**
     * Identity (username + realm) of the CardDAV auth info provisioned by
     * [apply], persisted as a string list holding exactly one entry formatted
     * `<username>@<realm>`. Reading it back splits on the LAST `@` so usernames
     * that themselves contain `@` (e-mail style logins) stay intact - realms
     * never contain `@`.
     */
    private const val CONFIG_MANAGED_AUTH_KEY = "carddav_auth"

    private const val INTERN_LIST_NAME = "Intern"
    private const val EXTERN_LIST_NAME = "Extern"

    @WorkerThread
    fun apply(core: Core) {
        val config = core.config
        if (config.hasSection(CONFIG_SECTION) == 0) {
            Log.i(
                "$TAG No [$CONFIG_SECTION] configuration section at all, stock configuration, nothing to do"
            )
            return
        }

        val internUrl = config.getString(CONFIG_SECTION, CONFIG_INTERN_URL_KEY, "").orEmpty().trim()
        val externUrl = config.getString(CONFIG_SECTION, CONFIG_EXTERN_URL_KEY, "").orEmpty().trim()

        val desiredLists = arrayListOf<Pair<String, String>>()
        if (internUrl.isNotEmpty()) {
            desiredLists.add(INTERN_LIST_NAME to internUrl)
        }
        if (externUrl.isNotEmpty()) {
            desiredLists.add(EXTERN_LIST_NAME to externUrl)
        }
        val desiredUris = desiredLists.map { it.second }.toSet()

        val previouslyOwnedUris = readOwnedFriendListUris(config)
        for (friendList in core.friendsLists.toList()) {
            val uri = friendList.uri ?: continue
            // liblinphone persists the DISCOVERED collection URI (the
            // provisioned URL + "/book"), so ownership must be matched
            // /book-aware — an exact compare misses every list this app
            // provisioned itself.
            val isOwned = previouslyOwnedUris.any { isSameBookUri(uri, it) }
            val isDesired = desiredUris.any { isSameBookUri(uri, it) }
            if (isOwned && !isDesired) {
                Log.i(
                    "$TAG Friend list [${friendList.displayName}] with URI [$uri] was provisioned by us but is no longer in configuration, removing it"
                )
                core.removeFriendList(friendList)
            }
        }

        if (desiredLists.isEmpty()) {
            Log.i(
                "$TAG No CardDAV URL left in [$CONFIG_SECTION] configuration section, all provisioned friend lists have been removed and none will be created"
            )
            removeOwnedAuthInfo(core, config)
            config.setStringList(
                CONFIG_MANAGED_SECTION,
                CONFIG_FRIEND_LIST_URIS_KEY,
                arrayOf()
            )
            return
        }

        val username = config.getString(CONFIG_SECTION, CONFIG_USERNAME_KEY, "").orEmpty().trim()
        val password = config.getString(CONFIG_SECTION, CONFIG_PASSWORD_KEY, "").orEmpty().trim()
        val realm = config.getString(CONFIG_SECTION, CONFIG_REALM_KEY, "").orEmpty().trim()
        if (username.isNotEmpty() && password.isNotEmpty() && realm.isNotEmpty()) {
            // Rotating the managed identity must drop the previously owned auth
            // info here, otherwise full deprovisioning would only remove the
            // newest one and the stale identity (and its secret) would leak.
            val ownedAuthIdentity = readOwnedAuthIdentity(config)
            if (ownedAuthIdentity != null && ownedAuthIdentity != (username to realm)) {
                val (oldUsername, oldRealm) = ownedAuthIdentity
                val oldAuthInfo = core.findAuthInfo(oldRealm, oldUsername, null)
                if (oldAuthInfo != null) {
                    Log.i(
                        "$TAG Auth info with username [$oldUsername] and realm [$oldRealm] was provisioned by us but the identity changed, removing it"
                    )
                    core.removeAuthInfo(oldAuthInfo)
                } else {
                    Log.i(
                        "$TAG Auth info with username [$oldUsername] and realm [$oldRealm] was provisioned by us and the identity changed, but it is already gone, nothing to remove"
                    )
                }
            }
            val foundAuthInfo = core.findAuthInfo(realm, username, null)
            if (foundAuthInfo != null && foundAuthInfo.password == password) {
                Log.i(
                    "$TAG Auth info with username [$username] and realm [$realm] already exists with the provisioned password, keeping it"
                )
            } else {
                if (foundAuthInfo != null) {
                    Log.i(
                        "$TAG Auth info with username [$username] and realm [$realm] already exists, replacing it to rotate its password"
                    )
                    core.removeAuthInfo(foundAuthInfo)
                } else {
                    Log.i("$TAG Adding auth info with username [$username] and realm [$realm]")
                }
                val authInfo = Factory.instance().createAuthInfo(
                    username,
                    null,
                    password,
                    null,
                    realm,
                    null
                )
                core.addAuthInfo(authInfo)
            }
            Log.i("$TAG Persisting provisioned CardDAV auth identity [$username@$realm]")
            config.setStringList(
                CONFIG_MANAGED_SECTION,
                CONFIG_MANAGED_AUTH_KEY,
                arrayOf("$username@$realm")
            )
        } else {
            Log.i(
                "$TAG CardDAV credentials in [$CONFIG_SECTION] configuration section incomplete, skipping auth info"
            )
        }

        for ((displayName, url) in desiredLists) {
            upsertCardDavFriendList(core, displayName, url)
        }

        Log.i("$TAG Persisting [${desiredUris.size}] provisioned friend list URI(s)")
        config.setStringList(
            CONFIG_MANAGED_SECTION,
            CONFIG_FRIEND_LIST_URIS_KEY,
            desiredUris.toTypedArray()
        )
    }

    /**
     * Drops every friend without a loadable vCard from the CardDAV friend lists
     * and returns how many were removed. Must run at every core start BEFORE
     * the first CardDAV synchronization.
     *
     * liblinphone 5.5.16 stores a CardDAV contact's vCard text in the core
     * database and re-parses it on load. A stored vCard it cannot parse (e.g. a
     * TEL value that was trimmed to empty when saved) yields a friend with a
     * NULL vCard, and the next CardDAV comparison dereferences it in
     * CardDAVContext::vcardsFetched: SIGSEGV on the Core Thread at every sync,
     * before the code that would have removed the contact. The next successful
     * synchronization re-creates every contact the server still has.
     */
    @WorkerThread
    fun removeFriendsWithoutVcard(core: Core): Int {
        var removed = 0
        for (friendList in core.friendsLists) {
            if (friendList.type != FriendList.Type.CardDAV) continue
            for (friend in friendList.friends) {
                if (friend.vcard == null) {
                    Log.w(
                        "$TAG Friend with ref key [${friend.refKey}] in CardDAV friend list [${friendList.displayName}] has no loadable vCard, removing it"
                    )
                    friendList.removeFriend(friend)
                    removed++
                }
            }
        }
        return removed
    }

    @WorkerThread
    private fun readOwnedFriendListUris(config: Config): Set<String> {
        return config.getStringList(CONFIG_MANAGED_SECTION, CONFIG_FRIEND_LIST_URIS_KEY, arrayOf())
            .toSet()
    }

    @WorkerThread
    private fun readOwnedAuthIdentity(config: Config): Pair<String, String>? {
        val entry = config.getStringList(CONFIG_MANAGED_SECTION, CONFIG_MANAGED_AUTH_KEY, arrayOf())
            .firstOrNull() ?: return null
        val username = entry.substringBeforeLast('@')
        val realm = entry.substringAfterLast('@')
        if (username.isEmpty() || realm.isEmpty()) {
            Log.w(
                "$TAG Persisted CardDAV auth identity [$entry] in [$CONFIG_MANAGED_SECTION] section is malformed, ignoring it"
            )
            return null
        }
        return username to realm
    }

    @WorkerThread
    private fun removeOwnedAuthInfo(core: Core, config: Config) {
        val ownedAuthIdentity = readOwnedAuthIdentity(config)
        if (ownedAuthIdentity != null) {
            val (username, realm) = ownedAuthIdentity
            val foundAuthInfo = core.findAuthInfo(realm, username, null)
            if (foundAuthInfo != null) {
                Log.i(
                    "$TAG Auth info with username [$username] and realm [$realm] was provisioned by us but no CardDAV URL is left, removing it"
                )
                core.removeAuthInfo(foundAuthInfo)
            } else {
                Log.i(
                    "$TAG Auth info with username [$username] and realm [$realm] was provisioned by us but is already gone, nothing to remove"
                )
            }
        } else {
            Log.i(
                "$TAG No CardDAV auth identity recorded in [$CONFIG_MANAGED_SECTION] section, nothing to remove"
            )
        }
        config.setStringList(
            CONFIG_MANAGED_SECTION,
            CONFIG_MANAGED_AUTH_KEY,
            arrayOf()
        )
    }

    @WorkerThread
    private fun upsertCardDavFriendList(core: Core, displayName: String, url: String) {
        // A re-enrollment with a different extension leaves the previously
        // provisioned "Intern"/"Extern" lists (our display names) pointing at
        // the OLD extension's addressbook, whose sync then fails with 401
        // under the new credentials. Repoint by removing the stale list and
        // re-creating it with the provisioned URI instead of stacking a
        // duplicate next to it.
        for (friendList in core.friendsLists.toList()) {
            val uri = friendList.uri ?: continue
            if (friendList.displayName == displayName && !isSameBookUri(uri, url)) {
                Log.i(
                    "$TAG Friend list [$displayName] with URI [$uri] doesn't match provisioned URI [$url] (enrollment changed?), removing and re-creating it"
                )
                core.removeFriendList(friendList)
            }
        }

        // liblinphone persists the DISCOVERED collection URI (provisioned
        // URL + "/book"), so the existing-list lookup must be /book-aware
        // or every run would create a duplicate list.
        val existingFriendList = core.friendsLists.find { isSameBookUri(it.uri ?: "", url) }
        if (existingFriendList != null) {
            if (existingFriendList.displayName != displayName) {
                Log.i(
                    "$TAG Friend list with URI [$url] was named [${existingFriendList.displayName}], resetting its display name to [$displayName]"
                )
            }
            existingFriendList.displayName = displayName
            Log.i(
                "$TAG CardDAV friend list [$displayName] with URI [$url] already exists, Contacts Manager will synchronize it at core start"
            )
            return
        }

        Log.i("$TAG Creating CardDAV friend list [$displayName] with URI [$url], synchronizing it")
        val friendList = core.createFriendList()
        friendList.displayName = displayName
        friendList.type = FriendList.Type.CardDAV
        friendList.uri = url
        friendList.isDatabaseStorageEnabled = true
        core.addFriendList(friendList)
        friendList.synchronizeFriendsFromServer()
    }

    @WorkerThread
    private fun isSameBookUri(listUri: String, provisionedUri: String): Boolean {
        return listUri == provisionedUri || listUri == "$provisionedUri/book"
    }
}
