package br.dev.painelmac.ui.devices

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.Card
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import br.dev.painelmac.PainelMacApp
import br.dev.painelmac.R
import br.dev.painelmac.data.remote.DiscoveredMac
import br.dev.painelmac.domain.Dedupe
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun DiscoveryTab(onPick: (DiscoveredMac) -> Unit) {
    val context = LocalContext.current
    val container = (context.applicationContext as PainelMacApp).container
    var discovered by remember { mutableStateOf<List<DiscoveredMac>>(emptyList()) }
    var searchingSeconds by remember { mutableStateOf(0) }

    val lifecycleOwner = LocalLifecycleOwner.current
    LaunchedEffect(lifecycleOwner) {
        // mDNS (e o MulticastLock) só com a tela em primeiro plano.
        lifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
            launch {
                while (true) {
                    delay(1_000)
                    searchingSeconds++
                }
            }
            container.discovery.discover().collect { found ->
                // serviceName duplicado derrubaria a LazyColumn.
                discovered = Dedupe.by(found) { it.serviceName }
            }
        }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Text(
            text = stringResource(R.string.discovery_searching),
            style = MaterialTheme.typography.bodyMedium,
        )
        if (discovered.isEmpty()) {
            Text(
                text = stringResource(R.string.discovery_empty),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            if (searchingSeconds >= 10) {
                Text(
                    text = stringResource(R.string.same_network_hint),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        } else {
            Text(
                text = stringResource(R.string.discovery_found_hint),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            LazyColumn(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                items(discovered, key = { it.serviceName }) { mac ->
                    Card(
                        onClick = { onPick(mac) },
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Column(modifier = Modifier.padding(16.dp)) {
                            Text(
                                text = mac.displayName,
                                style = MaterialTheme.typography.titleMedium,
                            )
                            Text(
                                text = stringResource(
                                    R.string.mac_address, mac.host, mac.port,
                                ),
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                }
            }
        }
    }
}
