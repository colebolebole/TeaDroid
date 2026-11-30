package app.teadroid.ui.user

import android.app.Application
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.util.Base64
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ArrowBack
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.outlined.Delete
import androidx.compose.material.icons.outlined.PhotoCamera
import androidx.compose.material3.ExtendedFloatingActionButton
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LoadingIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import androidx.navigation.NavController
import app.teadroid.data.Graph
import app.teadroid.data.UserSettings
import app.teadroid.ui.common.CookieAvatar
import app.teadroid.ui.common.ErrorState
import app.teadroid.ui.common.LoadingBox
import app.teadroid.ui.common.PullableCenter
import app.teadroid.ui.common.RefreshBox
import app.teadroid.ui.common.Single
import app.teadroid.ui.common.navViewModel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream

class EditProfileVM(app: Application) : AndroidViewModel(app) {
    private val api = Graph.api

    val settings = Single(viewModelScope) { api.userSettings() }

    var fullName by mutableStateOf("")
    var description by mutableStateOf("")
    var location by mutableStateOf("")
    var website by mutableStateOf("")
    var hideEmail by mutableStateOf(false)
    var hideActivity by mutableStateOf(false)

    var avatarUrl by mutableStateOf(Graph.session.avatarUrl)
    var busy by mutableStateOf(false)
    var message by mutableStateOf<String?>(null)
    private var filled = false

    var refreshing by mutableStateOf(false)
        private set

    init {
        settings.start()
    }

    /** Pull-to-refresh: reloads the server's copy and resets the form to it. */
    fun refresh() {
        viewModelScope.launch {
            refreshing = true
            try {
                val s = api.userSettings()
                filled = false
                fillFrom(s)
                avatarUrl = api.me().avatarUrl
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                message = e.message ?: "Couldn't refresh"
            } finally {
                refreshing = false
            }
        }
    }

    /** Copies loaded settings into the form once (cached value first, the network refresh must not clobber edits). */
    fun fillFrom(s: UserSettings) {
        if (filled) return
        filled = true
        fullName = s.fullName
        description = s.description
        location = s.location
        website = s.website
        hideEmail = s.hideEmail
        hideActivity = s.hideActivity
    }

    fun save(onDone: () -> Unit) {
        viewModelScope.launch {
            busy = true
            try {
                api.updateSettings(
                    UserSettings(
                        fullName = fullName.trim(),
                        description = description.trim(),
                        location = location.trim(),
                        website = website.trim(),
                        hideEmail = hideEmail,
                        hideActivity = hideActivity,
                    ),
                )
                refreshMe()
                onDone()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                message = e.message ?: "Couldn't save your profile"
            } finally {
                busy = false
            }
        }
    }

    fun pickAvatar(uri: Uri) {
        viewModelScope.launch {
            busy = true
            try {
                val encoded = withContext(Dispatchers.IO) { encodeAvatar(uri) }
                api.setAvatar(encoded)
                refreshMe()
                message = "Photo updated"
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                message = e.message ?: "Couldn't update your photo"
            } finally {
                busy = false
            }
        }
    }

    fun removeAvatar() {
        viewModelScope.launch {
            busy = true
            try {
                api.removeAvatar()
                refreshMe()
                message = "Photo removed"
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                message = e.message ?: "Couldn't remove your photo"
            } finally {
                busy = false
            }
        }
    }

    private suspend fun refreshMe() {
        val me = api.me()
        Graph.session.saveUser(me)
        avatarUrl = me.avatarUrl
        Graph.session.profileChanged()
    }

    /** Decodes the picked image, scales it down to at most 512px and returns base64 JPEG. */
    private fun encodeAvatar(uri: Uri): String {
        val resolver = getApplication<Application>().contentResolver
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        resolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, bounds) }
        var sample = 1
        while (bounds.outWidth / sample > 1024 || bounds.outHeight / sample > 1024) sample *= 2
        val opts = BitmapFactory.Options().apply { inSampleSize = sample }
        val decoded = resolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, opts) }
            ?: error("Couldn't read that image")
        val scale = 512f / maxOf(decoded.width, decoded.height)
        val bitmap = if (scale < 1f) {
            Bitmap.createScaledBitmap(decoded, (decoded.width * scale).toInt().coerceAtLeast(1), (decoded.height * scale).toInt().coerceAtLeast(1), true)
        } else decoded
        val out = ByteArrayOutputStream()
        bitmap.compress(Bitmap.CompressFormat.JPEG, 90, out)
        return Base64.encodeToString(out.toByteArray(), Base64.NO_WRAP)
    }
}

@Composable
fun EditProfileScreen(nav: NavController) {
    val vm = navViewModel { _ -> EditProfileVM(Graph.application) }
    val snackbar = remember { SnackbarHostState() }
    val loaded = vm.settings.value

    LaunchedEffect(loaded) { loaded?.let(vm::fillFrom) }
    LaunchedEffect(vm.message) { vm.message?.let { snackbar.showSnackbar(it); vm.message = null } }

    val picker = rememberLauncherForActivityResult(ActivityResultContracts.PickVisualMedia()) { uri ->
        if (uri != null) vm.pickAvatar(uri)
    }

    Scaffold(
        snackbarHost = { SnackbarHost(snackbar) },
        topBar = {
            TopAppBar(
                title = { Text("Edit profile") },
                navigationIcon = {
                    IconButton(onClick = { nav.popBackStack() }) { Icon(Icons.AutoMirrored.Outlined.ArrowBack, "Back") }
                },
            )
        },
        floatingActionButton = {
            if (loaded != null) {
                ExtendedFloatingActionButton(
                    onClick = { if (!vm.busy) vm.save { nav.popBackStack() } },
                    icon = { if (vm.busy) LoadingIndicator(Modifier.size(24.dp)) else Icon(Icons.Filled.Check, null) },
                    text = { Text("Save") },
                )
            }
        },
    ) { pad ->
        RefreshBox(vm.refreshing, vm::refresh, Modifier.padding(pad)) { when {
            loaded == null && vm.settings.error != null -> PullableCenter { ErrorState(vm.settings.error ?: "", vm.settings::load) }
            loaded == null -> PullableCenter { LoadingBox() }
            else -> Column(
                Modifier.fillMaxSize().imePadding().verticalScroll(rememberScrollState()).padding(horizontal = 16.dp, vertical = 8.dp),
                verticalArrangement = Arrangement.spacedBy(16.dp),
            ) {
                Row(
                    Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(16.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    CookieAvatar(vm.avatarUrl, Graph.session.username, size = 88.dp)
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        FilledTonalButton(
                            onClick = { picker.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly)) },
                            enabled = !vm.busy,
                        ) {
                            Icon(Icons.Outlined.PhotoCamera, null, Modifier.size(18.dp))
                            Text("  Change photo")
                        }
                        OutlinedButton(onClick = vm::removeAvatar, enabled = !vm.busy) {
                            Icon(Icons.Outlined.Delete, null, Modifier.size(18.dp))
                            Text("  Remove")
                        }
                    }
                }
                OutlinedTextField(
                    value = vm.fullName, onValueChange = { vm.fullName = it },
                    label = { Text("Display name") }, singleLine = true,
                    shape = RoundedCornerShape(20.dp), modifier = Modifier.fillMaxWidth(),
                )
                OutlinedTextField(
                    value = vm.description, onValueChange = { vm.description = it },
                    label = { Text("Bio") }, minLines = 3,
                    shape = RoundedCornerShape(20.dp), modifier = Modifier.fillMaxWidth(),
                )
                OutlinedTextField(
                    value = vm.location, onValueChange = { vm.location = it },
                    label = { Text("Location") }, singleLine = true,
                    shape = RoundedCornerShape(20.dp), modifier = Modifier.fillMaxWidth(),
                )
                OutlinedTextField(
                    value = vm.website, onValueChange = { vm.website = it },
                    label = { Text("Website") }, singleLine = true,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri),
                    shape = RoundedCornerShape(20.dp), modifier = Modifier.fillMaxWidth(),
                )
                ToggleRow("Hide email address", "Don't show your email on your profile", vm.hideEmail) { vm.hideEmail = it }
                ToggleRow("Hide activity", "Keep your activity feed private", vm.hideActivity) { vm.hideActivity = it }
                Column(Modifier.padding(bottom = 72.dp)) {}
            }
        } }
    }
}

@Composable
private fun ToggleRow(title: String, subtitle: String, checked: Boolean, onChange: (Boolean) -> Unit) {
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        Column(Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.titleMedium)
            Text(subtitle, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        Switch(checked = checked, onCheckedChange = onChange)
    }
}
