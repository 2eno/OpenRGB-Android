package dev.eno2.openrgbremote.core.data.repository

import android.content.Context
import androidx.room.Room
import androidx.test.platform.app.InstrumentationRegistry
import dev.eno2.openrgbremote.core.data.db.AppDatabase
import dev.eno2.openrgbremote.core.data.db.FavoriteColorEntity
import dev.eno2.openrgbremote.core.data.profile.RoomProfileRepository
import dev.eno2.openrgbremote.core.domain.model.ColorLayout
import dev.eno2.openrgbremote.core.domain.model.JumpHost
import dev.eno2.openrgbremote.core.domain.model.Profile
import dev.eno2.openrgbremote.core.domain.model.ProfileAnimation
import dev.eno2.openrgbremote.core.domain.model.QuickAction
import dev.eno2.openrgbremote.core.domain.model.Schedule
import dev.eno2.openrgbremote.core.domain.model.Server
import dev.eno2.openrgbremote.core.domain.model.SshAuth
import dev.eno2.openrgbremote.core.domain.model.SshHostKey
import dev.eno2.openrgbremote.core.effects.EffectId
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.time.DayOfWeek
import java.time.LocalTime
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The Room repositories against a real in-memory database: mapping, ordering, update and delete. */
@RunWith(RobolectricTestRunner::class)
class RoomRepositoriesTest {
    private lateinit var db: AppDatabase

    @Before
    fun setUp() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).allowMainThreadQueries().build()
    }

    @After
    fun tearDown() = db.close()

    // --- servers ---

    @Test
    fun `server round trip with jump host`() = runTest {
        val repo = RoomServerRepository(db.serverDao())
        val server = Server(
            name = "Gaming-PC", host = "127.0.0.1", port = 6742, autoConnect = false, createdAtMillis = 7,
            jumpHost = JumpHost("pi.local", 2222, "pi", SshAuth.PASSWORD, SshHostKey("ssh-ed25519", "AAAA")),
        )
        val id = repo.save(server)
        assertNotEquals(0L, id)
        assertEquals(server.copy(id = id), repo.getServer(id))
        assertEquals(listOf(server.copy(id = id)), repo.observeServers().first())
    }

    @Test
    fun `server without jump host and unconfirmed host key`() = runTest {
        val repo = RoomServerRepository(db.serverDao())
        val direct = repo.getServer(repo.save(Server(name = "A", host = "10.0.0.2")))
        assertNull(direct?.jumpHost)
        val unconfirmed = repo.getServer(repo.save(Server(name = "B", host = "127.0.0.1", jumpHost = JumpHost("h", username = "u"))))
        assertNull(unconfirmed?.jumpHost?.hostKey)
        assertEquals(22, unconfirmed?.jumpHost?.port)
    }

    @Test
    fun `server update delete and ordering`() = runTest {
        val repo = RoomServerRepository(db.serverDao())
        val b = repo.save(Server(name = "bravo", host = "10.0.0.1"))
        val a = repo.save(Server(name = "Alpha", host = "10.0.0.2"))
        assertEquals(listOf("Alpha", "bravo"), repo.observeServers().first().map { it.name })

        assertEquals(b, repo.save(repo.getServer(b)!!.copy(name = "Zulu", jumpHost = JumpHost("j", username = "u"))))
        assertEquals(listOf("Alpha", "Zulu"), repo.observeServers().first().map { it.name })
        assertEquals("j", repo.getServer(b)?.jumpHost?.host)
        // Dropping the jump host again clears it.
        repo.save(repo.getServer(b)!!.copy(jumpHost = null))
        assertNull(repo.getServer(b)?.jumpHost)

        repo.delete(a)
        assertNull(repo.getServer(a))
        assertEquals(listOf(b), repo.observeServers().first().map { it.id })
    }

    @Test
    fun `findByAddress distinguishes jump hosts`() = runTest {
        val repo = RoomServerRepository(db.serverDao())
        val direct = repo.save(Server(name = "d", host = "127.0.0.1"))
        val viaJump = repo.save(Server(name = "j", host = "127.0.0.1", jumpHost = JumpHost("pi", username = "u")))
        assertEquals(direct, repo.findByAddress("127.0.0.1", 6742, null)?.id)
        assertEquals(viaJump, repo.findByAddress("127.0.0.1", 6742, "pi")?.id)
        assertNull(repo.findByAddress("127.0.0.1", 6742, "other"))
        assertNull(repo.findByAddress("127.0.0.1", 1, null))
    }

    // --- profiles ---

    @Test
    fun `profile round trip static and animated`() = runTest {
        val repo = RoomProfileRepository(db.profileDao())
        val static = Profile(name = "Desk", colors = listOf(0xFF0000, 0x0000FF), layout = ColorLayout.BLOCKS, brightness = 0.5f, createdAtMillis = 3)
        val animated = Profile(
            name = "Anim", colors = listOf(0x00FF00), createdAtMillis = 4,
            animation = ProfileAnimation(EffectId.entries.first(), 1.5f, true),
        )
        val s = repo.save(static)
        val a = repo.save(animated)
        assertEquals(static.copy(id = s), repo.getProfile(s))
        assertEquals(animated.copy(id = a), repo.getProfile(a))
        assertEquals(listOf("Anim", "Desk"), repo.observeProfiles().first().map { it.name })
    }

    @Test
    fun `profile update and delete`() = runTest {
        val repo = RoomProfileRepository(db.profileDao())
        val id = repo.save(Profile(name = "P", colors = listOf(0x010203)))
        assertEquals(id, repo.save(repo.getProfile(id)!!.copy(name = "Q", colors = listOf(0x000001, 0xABCDEF), layout = ColorLayout.ALTERNATING)))
        assertEquals(Profile(id, "Q", listOf(0x000001, 0xABCDEF), ColorLayout.ALTERNATING), repo.getProfile(id))
        repo.delete(id)
        assertNull(repo.getProfile(id))
        assertTrue(repo.observeProfiles().first().isEmpty())
    }

    @Test
    fun `empty profile has no colors`() = runTest {
        val repo = RoomProfileRepository(db.profileDao())
        val id = repo.save(Profile(name = "Empty", colors = emptyList()))
        assertEquals(emptyList(), repo.getProfile(id)?.colors)
    }

    // --- schedules ---

    @Test
    fun `schedule round trip update and delete`() = runTest {
        val repo = RoomScheduleRepository(db.scheduleDao())
        val schedule = Schedule(time = LocalTime.of(22, 30), days = setOf(DayOfWeek.MONDAY, DayOfWeek.SUNDAY), action = QuickAction.Off)
        val id = repo.save(schedule)
        assertEquals(schedule.copy(id = id), repo.getSchedule(id))
        assertEquals(listOf(schedule.copy(id = id)), repo.observeSchedules().first())

        val changed = schedule.copy(id = id, time = LocalTime.of(6, 5), days = DayOfWeek.entries.toSet(), action = QuickAction.ApplyProfile(4), enabled = false)
        assertEquals(id, repo.save(changed))
        assertEquals(changed, repo.getSchedule(id))

        repo.delete(id)
        assertNull(repo.getSchedule(id))
        assertTrue(repo.observeSchedules().first().isEmpty())
    }

    @Test
    fun `schedule with no days survives and invalid stored action is skipped`() = runTest {
        val repo = RoomScheduleRepository(db.scheduleDao())
        val id = repo.save(Schedule(time = LocalTime.MIDNIGHT, days = emptySet(), action = QuickAction.Off))
        assertEquals(emptySet(), repo.getSchedule(id)?.days)
        db.openHelper.writableDatabase.execSQL("INSERT INTO schedules (minute_of_day, days, action, enabled) VALUES (60, 1, 'garbage', 1)")
        assertEquals(listOf(id), repo.observeSchedules().first().map { it.id })
    }

    // --- favorite colors ---

    @Test
    fun `favorite colors are de-duplicated and masked to rgb`() = runTest {
        val repo = RoomFavoriteColorRepository(db.favoriteColorDao())
        repo.add(0xFF0000)
        repo.add(0xFF0000)
        repo.add(0xFFFF0000.toInt()) // alpha bits are dropped, so this is the same color
        assertEquals(listOf(0xFF0000), repo.observeFavorites().first())
    }

    @Test
    fun `favorite colors newest first and remove`() = runTest {
        val dao = db.favoriteColorDao()
        val repo = RoomFavoriteColorRepository(dao)
        dao.insert(FavoriteColorEntity(0x111111, 1))
        dao.insert(FavoriteColorEntity(0x222222, 3))
        dao.insert(FavoriteColorEntity(0x333333, 2))
        assertEquals(listOf(0x222222, 0x333333, 0x111111), repo.observeFavorites().first())
        repo.remove(0xFF333333.toInt())
        assertEquals(listOf(0x222222, 0x111111), repo.observeFavorites().first())
        repo.remove(0x999999) // unknown color: no-op
        assertEquals(2, repo.observeFavorites().first().size)
    }
}
