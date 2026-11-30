package app.teadroid.ui.user

import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ArrowBack
import androidx.compose.material.icons.outlined.Person
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LargeFlexibleTopAppBar
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.unit.dp
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import androidx.navigation.NavController
import app.teadroid.data.Graph
import app.teadroid.ui.common.Paged
import app.teadroid.ui.common.PagedLazyColumn
import app.teadroid.ui.common.UserRow
import app.teadroid.ui.common.navViewModel
import app.teadroid.ui.nav.Routes

class FollowsVM(h: SavedStateHandle) : ViewModel() {
    val name: String = h.get<String>("name").orEmpty()
    val followers: Boolean = h.get<String>("kind") != "following"
    private val isMe = name.equals(Graph.session.username, ignoreCase = true)
    private val api = Graph.api

    val users = Paged(viewModelScope) { p, l ->
        if (followers) api.followers(name, isMe, p, l) else api.following(name, isMe, p, l)
    }
}

@Composable
fun FollowsScreen(nav: NavController) {
    val vm = navViewModel { FollowsVM(it) }
    LaunchedEffect(Unit) { vm.users.ensureLoaded() }
    val scroll = TopAppBarDefaults.exitUntilCollapsedScrollBehavior()
    val title = if (vm.followers) "Followers" else "Following"

    Scaffold(
        modifier = Modifier.nestedScroll(scroll.nestedScrollConnection),
        topBar = {
            LargeFlexibleTopAppBar(
                title = { Text(title) },
                navigationIcon = {
                    IconButton(onClick = { nav.popBackStack() }) { Icon(Icons.AutoMirrored.Outlined.ArrowBack, "Back") }
                },
                scrollBehavior = scroll,
            )
        },
    ) { pad ->
        PagedLazyColumn(
            paged = vm.users,
            emptyIcon = Icons.Outlined.Person,
            emptyTitle = if (vm.followers) "No followers yet" else "Not following anyone yet",
            modifier = Modifier.padding(pad),
            contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 4.dp, bottom = 24.dp),
        ) { _, user, shape ->
            UserRow(user, shape) { nav.navigate(Routes.user(user.login)) }
        }
    }
}
