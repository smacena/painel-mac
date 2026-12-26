package br.dev.painelmac.ui.devices

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import br.dev.painelmac.R
import br.dev.painelmac.ui.components.SwitchRow

@Composable
internal fun ManualTab(
    form: ManualForm,
    onFormChange: (ManualForm) -> Unit,
    busy: Boolean,
    onTest: () -> Unit,
    onPair: () -> Unit,
) {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        OutlinedTextField(
            value = form.name,
            onValueChange = { onFormChange(form.copy(name = it)) },
            label = { Text(stringResource(R.string.manual_name_label)) },
            singleLine = true,
            modifier = Modifier.fillMaxWidth(),
        )
        OutlinedTextField(
            value = form.host,
            onValueChange = { onFormChange(form.copy(host = it)) },
            label = { Text(stringResource(R.string.manual_host_label)) },
            singleLine = true,
            keyboardOptions = KeyboardOptions(
                capitalization = KeyboardCapitalization.None,
                autoCorrectEnabled = false,
                keyboardType = KeyboardType.Uri,
            ),
            modifier = Modifier.fillMaxWidth(),
        )
        OutlinedTextField(
            value = form.port,
            onValueChange = { value ->
                onFormChange(form.copy(port = value.filter { it.isDigit() }))
            },
            label = { Text(stringResource(R.string.manual_port_label)) },
            singleLine = true,
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
            modifier = Modifier.fillMaxWidth(),
        )
        OutlinedTextField(
            value = form.credential,
            onValueChange = { onFormChange(form.copy(credential = it)) },
            label = { Text(stringResource(R.string.manual_credential_label)) },
            supportingText = {
                Text(stringResource(R.string.manual_credential_hint))
            },
            singleLine = true,
            // Sem capitalização/autocorreção: código e token são exatos.
            // Token (43) ganha visual de senha; código curto fica legível.
            keyboardOptions = KeyboardOptions(
                capitalization = KeyboardCapitalization.None,
                autoCorrectEnabled = false,
                keyboardType = KeyboardType.Ascii,
            ),
            visualTransformation = if (form.credential.trim().length > 8) {
                PasswordVisualTransformation()
            } else {
                VisualTransformation.None
            },
            modifier = Modifier.fillMaxWidth(),
        )
        SwitchRow(
            title = stringResource(R.string.manual_tls_label),
            subtitle = stringResource(R.string.manual_tls_hint),
            checked = form.tls,
            onCheckedChange = { onFormChange(form.copy(tls = it)) },
        )
        if (form.tls) {
            OutlinedTextField(
                value = form.tlsFingerprint,
                onValueChange = {
                    onFormChange(form.copy(tlsFingerprint = it))
                },
                label = {
                    Text(stringResource(R.string.manual_tls_fingerprint_label))
                },
                singleLine = true,
                keyboardOptions = KeyboardOptions(
                    capitalization = KeyboardCapitalization.None,
                    autoCorrectEnabled = false,
                    keyboardType = KeyboardType.Ascii,
                ),
                modifier = Modifier.fillMaxWidth(),
            )
        }
        Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            OutlinedButton(onClick = onTest, enabled = !busy) {
                Text(stringResource(R.string.manual_test_button))
            }
            Button(onClick = onPair, enabled = !busy) {
                Text(stringResource(R.string.manual_pair_button))
            }
        }
        if (busy) {
            Text(stringResource(R.string.loading))
        }
    }
}
