package dk.meshcore.simple

import android.Manifest
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.Send
import androidx.compose.material.icons.filled.Bluetooth
import androidx.compose.material.icons.filled.Campaign
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class MainActivity : ComponentActivity() {
    private lateinit var bleManager: MeshCoreBleManager

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        bleManager = MeshCoreBleManager(applicationContext)

        setContent {
            MaterialTheme(colorScheme = lightColorScheme(
                primary = Color(0xFF0F62FE),
                secondary = Color(0xFF198038)
            )) {
                MeshCoreApp(bleManager)
            }
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        bleManager.disconnect()
    }
}

sealed class ActiveChat {
    data class ChannelChat(val channel: MeshChannel) : ActiveChat()
    data class DirectChat(val contact: MeshContact) : ActiveChat()
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun MeshCoreApp(ble: MeshCoreBleManager) {
    val connState by ble.connectionState.collectAsState()
    val devices by ble.scannedDevices.collectAsState()
    val nodeName by ble.nodeName.collectAsState()
    val statusText by ble.statusText.collectAsState()
    val contacts by ble.contacts.collectAsState()
    val channels by ble.channels.collectAsState()
    val messages by ble.messages.collectAsState()

    var permissionsGranted by remember { mutableStateOf(false) }
    var selectedTab by remember { mutableIntStateOf(0) }
    var activeChat by remember { mutableStateOf<ActiveChat?>(null) }

    val requiredPermissions = remember {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            arrayOf(Manifest.permission.BLUETOOTH_SCAN, Manifest.permission.BLUETOOTH_CONNECT)
        } else {
            arrayOf(Manifest.permission.ACCESS_FINE_LOCATION)
        }
    }

    val permissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { result ->
        permissionsGranted = result.values.all { it }
        if (permissionsGranted) ble.startScan()
    }

    LaunchedEffect(Unit) {
        permissionLauncher.launch(requiredPermissions)
    }

    if (activeChat != null && connState == ConnectionState.CONNECTED) {
        ChatScreen(
            chat = activeChat!!,
            messages = messages,
            onBack = { activeChat = null },
            onSend = { text ->
                when (val c = activeChat) {
                    is ActiveChat.ChannelChat -> ble.sendChannelMessage(c.channel.index, text)
                    is ActiveChat.DirectChat -> ble.sendDirectMessage(c.contact, text)
                    null -> Unit
                }
            }
        )
        return
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = {
                    Column {
                        Text("MeshCore Dansk", fontWeight = FontWeight.Bold, fontSize = 18.sp)
                        Text(statusText, fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                },
                actions = {
                    if (connState == ConnectionState.CONNECTED) {
                        IconButton(onClick = { ble.sendFloodAdvert() }) {
                            Icon(Icons.Default.Campaign, contentDescription = "Send Advert")
                        }
                        IconButton(onClick = { ble.refreshAll() }) {
                            Icon(Icons.Default.Refresh, contentDescription = "Opdater")
                        }
                        TextButton(onClick = { ble.disconnect() }) {
                            Text("Afbryd")
                        }
                    }
                }
            )
        }
    ) { padding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
                .padding(16.dp)
        ) {
            if (connState != ConnectionState.CONNECTED) {
                Button(
                    onClick = {
                        if (permissionsGranted) ble.startScan()
                        else permissionLauncher.launch(requiredPermissions)
                    },
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Icon(Icons.Default.Bluetooth, contentDescription = null)
                    Spacer(Modifier.width(8.dp))
                    Text(if (connState == ConnectionState.SCANNING) "Søger..." else "Søg efter T1000-E")
                }

                Spacer(Modifier.height(16.dp))

                if (devices.isEmpty()) {
                    Text(
                        "Tænd din SenseCAP T1000-E og tryk på søgeknappen ovenfor.",
                        color = Color.Gray
                    )
                } else {
                    LazyColumn(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        items(devices) { dev ->
                            Card(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clickable { ble.connect(dev.device) }
                            ) {
                                Row(
                                    modifier = Modifier.padding(16.dp),
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Column {
                                        Text(dev.name, fontWeight = FontWeight.Bold)
                                        Text(dev.address, fontSize = 12.sp, color = Color.Gray)
                                    }
                                    Text("${dev.rssi} dBm", fontSize = 12.sp)
                                }
                            }
                        }
                    }
                }
            } else {
                TabRow(selectedTabIndex = selectedTab) {
                    Tab(selected = selectedTab == 0, onClick = { selectedTab = 0 }, text = { Text("Kanaler (${channels.size})") })
                    Tab(selected = selectedTab == 1, onClick = { selectedTab = 1 }, text = { Text("Kontakter (${contacts.size})") })
                }

                Spacer(Modifier.height(12.dp))

                if (selectedTab == 0) {
                    LazyColumn(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        items(channels) { ch ->
                            val unreadCount = messages.count { it.threadId == "ch_${ch.index}" }
                            Card(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clickable { activeChat = ActiveChat.ChannelChat(ch) }
                            ) {
                                Row(
                                    modifier = Modifier.padding(16.dp),
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Column {
                                        Text("# ${ch.name}", fontWeight = FontWeight.Bold, fontSize = 16.sp)
                                        Text("Kanal ${ch.index}", fontSize = 12.sp, color = Color.Gray)
                                    }
                                    if (unreadCount > 0) {
                                        Badge { Text("$unreadCount") }
                                    }
                                }
                            }
                        }
                    }
                } else {
                    if (contacts.isEmpty()) {
                        Text(
                            "Ingen kontakter fundet endnu. Tryk på megafon-ikonet øverst for at sende et Advert, eller vent på at andre noder udsender deres.",
                            color = Color.Gray
                        )
                    } else {
                        LazyColumn(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            items(contacts) { contact ->
                                val msgCount = messages.count { it.threadId == "dm_${contact.prefixHex}" }
                                Card(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .clickable { activeChat = ActiveChat.DirectChat(contact) }
                                ) {
                                    Row(
                                        modifier = Modifier.padding(16.dp),
                                        horizontalArrangement = Arrangement.SpaceBetween,
                                        verticalAlignment = Alignment.CenterVertically
                                    ) {
                                        Column {
                                            Text(contact.name, fontWeight = FontWeight.Bold, fontSize = 16.sp)
                                            Text("ID: ${contact.prefixHex}", fontSize = 12.sp, color = Color.Gray)
                                        }
                                        if (msgCount > 0) {
                                            Badge { Text("$msgCount") }
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ChatScreen(
    chat: ActiveChat,
    messages: List<ChatMessage>,
    onBack: () -> Unit,
    onSend: (String) -> Unit
) {
    val threadId = when (chat) {
        is ActiveChat.ChannelChat -> "ch_${chat.channel.index}"
        is ActiveChat.DirectChat -> "dm_${chat.contact.prefixHex}"
    }
    val title = when (chat) {
        is ActiveChat.ChannelChat -> "# ${chat.channel.name}"
        is ActiveChat.DirectChat -> chat.contact.name
    }

    val threadMessages = remember(messages, threadId) {
        messages.filter { it.threadId == threadId }
    }
    var draft by remember { mutableStateOf("") }
    val listState = rememberLazyListState()
    val timeFormatter = remember { SimpleDateFormat("HH:mm", Locale.getDefault()) }

    LaunchedEffect(threadMessages.size) {
        if (threadMessages.isNotEmpty()) {
            listState.animateScrollToItem(threadMessages.size - 1)
        }
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(title, fontWeight = FontWeight.Bold) },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Tilbage")
                    }
                }
            )
        }
    ) { padding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
        ) {
            LazyColumn(
                state = listState,
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth()
                    .padding(horizontal = 12.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
                contentPadding = PaddingValues(vertical = 12.dp)
            ) {
                items(threadMessages, key = { it.id }) { msg ->
                    val align = if (msg.isOutgoing) Alignment.End else Alignment.Start
                    val bg = if (msg.isOutgoing) Color(0xFF0F62FE) else Color(0xFFE8EEF5)
                    val fg = if (msg.isOutgoing) Color.White else Color.Black
                    val timeStr = timeFormatter.format(Date(msg.timestampSec * 1000L))
                    val snrStr = msg.snr?.let { " • SNR ${"%.1f".format(it)} dB" } ?: ""

                    Column(modifier = Modifier.fillMaxWidth(), horizontalAlignment = align) {
                        Surface(
                            color = bg,
                            shape = RoundedCornerShape(14.dp),
                            modifier = Modifier.widthIn(max = 290.dp)
                        ) {
                            Column(modifier = Modifier.padding(10.dp)) {
                                if (!msg.isOutgoing) {
                                    Text(
                                        msg.senderName,
                                        fontWeight = FontWeight.Bold,
                                        fontSize = 12.sp,
                                        color = Color(0xFF0F62FE)
                                    )
                                }
                                Text(msg.text, color = fg, fontSize = 15.sp)
                                Text(
                                    "$timeStr$snrStr",
                                    fontSize = 10.sp,
                                    color = fg.copy(alpha = 0.75f),
                                    modifier = Modifier.align(Alignment.End)
                                )
                            }
                        }
                    }
                }
            }

            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(MaterialTheme.colorScheme.surface)
                    .padding(8.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                OutlinedTextField(
                    value = draft,
                    onValueChange = { if (it.length <= 133) draft = it },
                    modifier = Modifier.weight(1f),
                    placeholder = { Text("Skriv besked (maks 133 tegn)...") },
                    maxLines = 3
                )
                Spacer(Modifier.width(8.dp))
                IconButton(
                    onClick = {
                        if (draft.isNotBlank()) {
                            onSend(draft)
                            draft = ""
                        }
                    }
                ) {
                    Icon(Icons.AutoMirrored.Filled.Send, contentDescription = "Send", tint = Color(0xFF0F62FE))
                }
            }
        }
    }
}
