package thysttv

import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.ImageComposeScene
import kotlinx.coroutines.*
import java.nio.file.Files
import kotlin.test.*

class MultiGroupsTest {
    private fun member(login: String, id: String = "", name: String = login) =
        MultiGroupMember(id, login, name)

    private fun stream(login: String, viewers: Int = 100, live: Boolean = true, id: String = "1") =
        HelixItem(HelixKind.STREAM, login, login, broadcasterId = id, login = login, live = live, viewers = viewers)

    @Test fun createRenameEditAndDeleteGroupsWithValidationAndCapPreservation() {
        var data = MultiGroups()
        // Blank name or empty members are ignored.
        data = data.create("   ", listOf(member("alice")))
        data = data.create("Squad", emptyList())
        assertTrue(data.groups.isEmpty())

        // Create normalizes logins, deduplicates, strips control chars.
        data = data.create("  Raid\nNight  ", listOf(member("Alice", "10", "Alice"), member("alice", "10", "Dup"), member("bob", "", "Bob")), id = "g1")
        assertEquals(1, data.groups.size)
        val created = data.groups.single()
        assertEquals("RaidNight", created.name)
        assertEquals(listOf("alice", "bob"), created.members.map { it.login })

        // Rename preserves members and rejects blank names.
        data = data.rename("g1", "   ")
        assertEquals("RaidNight", data.groups.single().name)
        data = data.rename("g1", "Co-op Squad")
        assertEquals("Co-op Squad", data.groups.single().name)
        assertEquals(listOf("alice", "bob"), data.groups.single().members.map { it.login })

        // Edit members and name together.
        data = data.update("g1", "Evening Crew", listOf(member("bob", "20", "Bob"), member("charlie", "30", "Charlie")))
        assertEquals("Evening Crew", data.groups.single().name)
        assertEquals(listOf("bob", "charlie"), data.groups.single().members.map { it.login })

        // Caps at MAX_MEMBERS per group; creating at MAX_GROUPS refuses without evicting the oldest group.
        val manyMembers = (1..30).map { member("user$it", "$it") }
        data = data.create("Huge", manyMembers, id = "huge")
        assertEquals(MultiGroups.MAX_MEMBERS, data.groups.first { it.id == "huge" }.members.size)
        for (i in 1..60) data = data.create("Group $i", listOf(member("chan$i")), id = "cap-$i")
        assertEquals(MultiGroups.MAX_GROUPS, data.groups.size)
        assertTrue(data.full)
        assertTrue(data.groups.any { it.id == "g1" }, "Oldest group must not be silently evicted at cap")
        assertTrue(data.groups.none { it.id == "cap-60" }, "Extra group past cap is refused")

        // Delete removes only the matching group and frees a slot.
        data = data.delete("g1")
        assertEquals(MultiGroups.MAX_GROUPS - 1, data.groups.size)
        assertFalse(data.full)
        assertTrue(data.groups.none { it.id == "g1" })
    }

    @Test fun storeRoundTripsAndIgnoresCorruptEntries() {
        val dir = Files.createTempDirectory("thysttv-groups-")
        try {
            val file = dir.resolve(MultiGroupStore.FILE_NAME)
            val store = MultiGroupStore(file)
            assertTrue(store.load().groups.isEmpty())

            val saved = MultiGroups()
                .create("Tournament", listOf(member("alice", "101", "Alice"), member("bob", "", "Bob")), id = "tourney")
                .create("Chill", listOf(member("carol", "303", "Carol")), id = "chill")
            assertTrue(store.save(saved))
            assertEquals(saved, MultiGroupStore(file).load())

            Files.writeString(
                file,
                """{"format":"thysttv-multi-groups/1","groups":[
                    {"id":"../bad","name":"Evil","members":[{"login":"alice"}]},
                    {"id":"ok","name":"Good","members":[{"channelId":"notdigits","login":"Valid_User","displayName":"Valid"},{"login":"bad login!"}]},
                    {"id":"empty","name":"NoMembers","members":[]}
                ]}""",
            )
            val loaded = store.load()
            assertEquals(1, loaded.groups.size)
            assertEquals("ok", loaded.groups.single().id)
            assertEquals(listOf(MultiGroupMember("", "valid_user", "Valid")), loaded.groups.single().members)
        } finally {
            dir.toFile().deleteRecursively()
        }
    }

    @Test fun liveByLoginsQueriesUsersAndSortsLiveStreams() = runBlocking {
        var sentBody = ""
        val gql = TwitchGql { body ->
            sentBody = body
            HelixReply(
                200,
                """{"data":{"users":[
                    {"stream":{"id":"101","title":"Alpha live","viewersCount":250,"broadcaster":{"id":"10","login":"alpha","displayName":"Alpha"},"game":{"id":"1","displayName":"Chess"}}},
                    {"stream":null},
                    {"stream":{"id":"202","title":"Beta live","viewersCount":900,"broadcaster":{"id":"20","login":"beta","displayName":"Beta"},"game":{"id":"2","displayName":"Dota"}}}
                ]}}""",
            )
        }
        val live = gql.liveByLogins(listOf("Alpha", "offline", "beta", "alpha", "bad login!"))
        assertTrue("\"alpha\"" in sentBody && "\"beta\"" in sentBody && "bad login!" !in sentBody)
        assertEquals(listOf("beta", "alpha"), live.map { it.login })
        assertTrue(gql.liveByLogins(listOf("bad login!")).isEmpty())
    }

    @Test fun resolveLiveGroupCombinesIdAndLoginLookupsDeduplicatesAndSortsByViewers() = runBlocking {
        val group = MultiGroup(
            "g1",
            "Squad",
            listOf(
                member("alice", "10", "Alice"),
                member("bob", "", "Bob"),
                member("offline_chan", "20", "Offline"),
            ),
        )
        var queriedIds: List<String> = emptyList()
        var queriedLogins: List<String> = emptyList()
        val live = resolveLiveGroup(
            group,
            byIds = { ids -> queriedIds = ids; listOf(stream("alice", viewers = 500, id = "10")) },
            byLogins = { logins -> queriedLogins = logins; listOf(stream("bob", viewers = 1200, id = "11"), stream("alice", viewers = 500, id = "10")) },
        )
        assertEquals(listOf("10", "20"), queriedIds)
        assertEquals(listOf("bob"), queriedLogins)
        assertEquals(listOf("bob", "alice"), live.map { it.login })
    }

    @Test fun classifyGroupLaunchHandlesZeroOneMultiAndTooManyLive() {
        val group = MultiGroup("g1", "Squad", listOf(member("a"), member("b")))
        assertIs<GroupLaunchResult.NoneLive>(classifyGroupLaunch(group, emptyList()))
        assertIs<GroupLaunchResult.NoneLive>(classifyGroupLaunch(group, listOf(stream("a", live = false))))

        val single = assertIs<GroupLaunchResult.SingleLive>(classifyGroupLaunch(group, listOf(stream("a"))))
        assertEquals("a", single.stream.login)

        val multi = assertIs<GroupLaunchResult.MultiLive>(classifyGroupLaunch(group, listOf(stream("a"), stream("b"), stream("c"), stream("d"))))
        assertEquals(4, multi.streams.size)

        val tooMany = assertIs<GroupLaunchResult.TooManyLive>(classifyGroupLaunch(group, (1..6).map { stream("c$it", viewers = it * 100) }))
        assertEquals(6, tooMany.streams.size)
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test fun launcherCancelsStaleRequestsHandlesErrorsAndRoutesAllLiveCounts() {
        val time = TestTime()
        val scope = CoroutineScope(time + SupervisorJob())
        var openedSingle: HelixItem? = null
        var openedMulti: List<HelixItem>? = null
        var failNext = false
        val liveByGroup = mutableMapOf<String, Pair<Long, List<HelixItem>>>()
        val launcher = MultiGroupLauncher(
            scope = scope,
            resolve = { group ->
                val (wait, result) = liveByGroup[group.id] ?: (0L to emptyList())
                delay(wait)
                if (failNext) throw HelixException("Twitch offline")
                result
            },
            onOpenSingle = { openedSingle = it },
            onOpenMulti = { openedMulti = it },
        )
        try {
            val gSlow = MultiGroup("slow", "Slow", listOf(member("a")))
            val gFast = MultiGroup("fast", "Fast", listOf(member("b"), member("c")))
            val gEmpty = MultiGroup("empty", "Empty", listOf(member("z")))
            val gHuge = MultiGroup("huge", "Huge", (1..5).map { member("s$it") })

            liveByGroup["slow"] = 5_000L to listOf(stream("a"))
            liveByGroup["fast"] = 500L to listOf(stream("b"), stream("c"))
            liveByGroup["empty"] = 100L to emptyList()
            liveByGroup["huge"] = 100L to (1..5).map { stream("s$it", viewers = 1000 - it * 10) }

            // Launch slow, then immediately launch fast -> slow must NOT overwrite fast!
            launcher.launch(gSlow)
            time.pass(100)
            launcher.launch(gFast)
            time.pass(6_000)
            assertNull(openedSingle)
            assertEquals(listOf("b", "c"), openedMulti?.map { it.login })
            assertNull(launcher.launchingId)

            // Failed lookup sets notice and clears launchingId.
            failNext = true
            launcher.launch(gFast)
            time.pass(600)
            assertEquals("Twitch offline", launcher.notice)
            assertNull(launcher.launchingId)
            failNext = false

            // 0 live -> sets notice without opening player.
            launcher.launch(gEmpty)
            time.pass(200)
            assertNotNull(launcher.notice)
            assertNull(launcher.pickingLive)

            // 5 live -> populates pickingLive; cancel clears pickingLive too.
            launcher.launch(gHuge)
            time.pass(200)
            assertEquals(5, launcher.pickingLive?.streams?.size)
            launcher.cancel()
            assertNull(launcher.pickingLive)

            // Re-launch 5 live and open 1 selected -> single player.
            launcher.launch(gHuge)
            time.pass(200)
            launcher.openSelected(listOf(stream("s1")))
            assertEquals("s1", openedSingle?.login)
            assertNull(launcher.pickingLive)

            // Dismissing/cancelling during an in-flight launch prevents it from opening.
            openedSingle = null
            launcher.launch(gSlow)
            time.pass(1_000)
            launcher.cancel()
            time.pass(10_000)
            assertNull(openedSingle)
            assertNull(launcher.launchingId)
        } finally {
            scope.cancel()
        }
    }

    @Test fun hidingWhileAGroupResolvesBlocksBothPlayersAndStalePickerActions() {
        val scope = CoroutineScope(Dispatchers.Unconfined + SupervisorJob())
        val group = MultiGroup("g", "Squad", listOf(member("a"), member("b")))
        try {
            for (streams in listOf(listOf(stream("a")), listOf(stream("a"), stream("b")))) {
                var hidden = false
                var opened = 0
                var gate = CompletableDeferred<Unit>()
                val launcher = MultiGroupLauncher(
                    scope,
                    resolve = { withContext(NonCancellable) { gate.await() }; streams },
                    onOpenSingle = { opened++ },
                    onOpenMulti = { opened++ },
                    canOpen = { !hidden },
                )
                // Resolve in the gap before a visibility effect could run.
                launcher.launch(group)
                assertEquals(group.id, launcher.launchingId)
                hidden = true
                gate.complete(Unit)
                assertNull(launcher.launchingId)
                launcher.openSelected(streams)
                assertEquals(0, opened)

                // A quick reopen must not revive the request cancelled synchronously on hide.
                hidden = false
                gate = CompletableDeferred()
                launcher.launch(group)
                launcher.cancel()
                assertNull(launcher.launchingId)
                gate.complete(Unit)
                assertEquals(0, opened)
                launcher.launch(group)
                assertEquals(1, opened)
            }
        } finally { scope.cancel() }
    }

    @OptIn(ExperimentalComposeUiApi::class)
    @Test fun multiGroupsDialogRendersEmptyListEditorAndPickLiveScreens() {
        val scope = CoroutineScope(Dispatchers.Unconfined + SupervisorJob())
        try {
            val account = TwitchAccountState(scope)
            val groups = MultiGroupState()
            val fiveLive = (1..5).map { stream("chan$it", viewers = 1000 - it * 50, id = "$it") }
            val launcher = MultiGroupLauncher(scope, { fiveLive }, {}, {})
            val scene = ImageComposeScene(900, 680)
            try {
                // Empty list screen
                scene.setContent { MultiGroupsDialog(groups, launcher, account, DesktopSettings()) {} }
                scene.render().close()

                // Populated list screen
                groups.create("Squad", listOf(member("alice", "1", "Alice"), member("bob", "2", "Bob")))
                scene.setContent { MultiGroupsDialog(groups, launcher, account, DesktopSettings()) {} }
                scene.render().close()

                // Editor screen (e.g. Save as group from multi-stream)
                scene.setContent {
                    MultiGroupsDialog(
                        groups, launcher, account, DesktopSettings(),
                        initialEditor = "Alice & Bob" to listOf(member("alice", "1", "Alice"), member("bob", "2", "Bob")),
                    ) {}
                }
                scene.render().close()

                // >4 live picker screen
                launcher.launch(groups.groups.first())
                assertNotNull(launcher.pickingLive)
                scene.setContent { MultiGroupsDialog(groups, launcher, account, DesktopSettings()) {} }
                scene.render().close()
            } finally {
                scene.close()
            }
        } finally {
            scope.cancel()
        }
    }
}
