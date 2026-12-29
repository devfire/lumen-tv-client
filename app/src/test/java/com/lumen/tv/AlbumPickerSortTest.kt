package com.lumen.tv

import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.test.core.app.ApplicationProvider
import com.lumen.tv.data.Album
import com.lumen.tv.data.LumenApi
import com.lumen.tv.data.SessionStore
import com.lumen.tv.ui.AlbumPickerViewModel
import com.lumen.tv.data.AlbumSort
import com.lumen.tv.ui.sortAlbums
import java.io.File
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Pure ordering for the album picker: title default, created_at asc/desc. */
class AlbumSortTest {
    private fun album(id: Long, title: String?, createdAt: Long) =
        Album(id = id, account_id = 1, title = title, created_at = createdAt)

    // Server (title) order on the wire: Beta(200), alpha(100), untitled(300).
    private val wire = listOf(
        album(2, "Beta", 200),
        album(1, "alpha", 100),
        album(3, null, 300),
    )

    @Test
    fun titleSortKeepsUntitledLast() {
        // Case-insensitive: `alpha` sorts before `Beta`.
        assertEquals(listOf(1L, 2L, 3L), sortAlbums(wire, AlbumSort.Title).map { it.id })
    }

    @Test
    fun titleSortIsCaseInsensitive() {
        // The server's binary order is Mango, Zebra, apple; "Title A–Z"
        // must show apple, Mango, Zebra.
        val albums = listOf(
            album(1, "Mango", 0),
            album(2, "Zebra", 0),
            album(3, "apple", 0),
        )
        assertEquals(listOf(3L, 1L, 2L), sortAlbums(albums, AlbumSort.Title).map { it.id })
    }

    @Test
    fun createdAscSortsOldestFirst() {
        assertEquals(listOf(1L, 2L, 3L), sortAlbums(wire, AlbumSort.CreatedAsc).map { it.id })
    }

    @Test
    fun createdDescSortsNewestFirst() {
        assertEquals(listOf(3L, 2L, 1L), sortAlbums(wire, AlbumSort.CreatedDesc).map { it.id })
    }

    @Test
    fun createdTiesFallBackToIdOrder() {
        // Same timestamp (e.g. all `0` from a server predating created_at):
        // id is assigned in first-seen order, so date orders must not
        // collapse onto the title order.
        val tied = listOf(album(5, "Zulu", 0), album(4, "Alpha", 0), album(6, null, 0))
        assertEquals(listOf(4L, 5L, 6L), sortAlbums(tied, AlbumSort.CreatedAsc).map { it.id })
        assertEquals(listOf(6L, 5L, 4L), sortAlbums(tied, AlbumSort.CreatedDesc).map { it.id })
    }

    @Test
    fun sortCyclesAndUnknownWireValueFallsBackToTitle() {
        assertEquals(AlbumSort.CreatedAsc, AlbumSort.Title.next())
        assertEquals(AlbumSort.CreatedDesc, AlbumSort.CreatedAsc.next())
        assertEquals(AlbumSort.Title, AlbumSort.CreatedDesc.next())
        assertEquals(AlbumSort.CreatedDesc, AlbumSort.fromWire("CreatedDesc"))
        assertEquals(AlbumSort.Title, AlbumSort.fromWire("bogus"))
        assertEquals(AlbumSort.Title, AlbumSort.fromWire(null))
    }
}

/** The picker restores the persisted sort on load and persists cycling. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class AlbumPickerSortViewModelTest {
    @get:Rule
    val tmp = TemporaryFolder()

    private lateinit var server: MockWebServer
    private lateinit var storeScope: CoroutineScope
    private lateinit var store: SessionStore

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
        storeScope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val prefs = PreferenceDataStoreFactory.create(scope = storeScope) {
            File(tmp.root, "albumsort-${System.nanoTime()}.preferences_pb")
        }
        store = SessionStore(
            ApplicationProvider.getApplicationContext(),
            prefs,
            testTokenCrypto(),
            io = Dispatchers.Unconfined,
        )
    }

    @After
    fun tearDown() {
        server.shutdown()
        storeScope.cancel()
        Dispatchers.resetMain()
    }

    private fun enqueueAlbums() {
        server.enqueue(
            MockResponse().setResponseCode(200)
                .addHeader("Content-Type", "application/json")
                .setBody(
                    """{"albums":[
                        {"id":2,"account_id":1,"title":"Beta","created_at":200},
                        {"id":1,"account_id":1,"title":"alpha","created_at":100}
                    ]}""",
                ),
        )
    }

    @Test
    fun restoresPersistedSortAndCyclingPersists() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        store.setAlbumSort("CreatedDesc")
        enqueueAlbums()
        val vm = AlbumPickerViewModel(
            LumenApi(server.url("/"), directOkHttpClient()),
            store,
            io = Dispatchers.Main,
        )
        vm.refresh()
        runCurrent()

        assertEquals(AlbumSort.CreatedDesc, vm.state.value.sort)
        assertEquals(
            listOf(2L, 1L),
            sortAlbums(vm.state.value.albums, vm.state.value.sort).map { it.id },
        )

        vm.cycleSort()
        runCurrent()
        assertEquals(AlbumSort.Title, vm.state.value.sort)
        assertEquals("Title", store.session.first().albumSort)
    }

    @Test
    fun refreshPicksUpNewAlbumsAndKeepsThemWhenALaterOneFails() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        server.enqueue(MockResponse().setBody("""{"albums":[]}"""))
        enqueueAlbums()
        server.enqueue(MockResponse().setResponseCode(403).setBody("""{"error":{"code":"forbidden"}}"""))
        val vm = AlbumPickerViewModel(
            LumenApi(server.url("/"), directOkHttpClient()),
            store,
            io = Dispatchers.Main,
        )
        repeat(3) {
            vm.refresh()
            runCurrent()
        }

        assertEquals(listOf(2L, 1L), vm.state.value.albums.map { it.id })
        assertEquals(null, vm.state.value.error)
    }
}
