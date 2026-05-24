package com.whatsapp.sender.ui.screens

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import com.whatsapp.sender.ui.viewmodels.SetupViewModel

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SetupWizardScreen(
    onComplete: () -> Unit,
    viewModel: SetupViewModel = viewModel(),
) {
    val state by viewModel.state.collectAsStateWithLifecycle()

    Scaffold(
        topBar = {
            TopAppBar(title = { Text("Setup") })
        },
    ) { padding ->
        Column(
            modifier = Modifier
                .padding(padding)
                .fillMaxSize()
                .verticalScroll(rememberScrollState())
                .padding(24.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            Text(
                text = "Connect to your Supabase project",
                style = MaterialTheme.typography.headlineMedium,
            )
            Text(
                text = "Paste your project URL and anon key. They are stored encrypted on this device only.",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            OutlinedTextField(
                value = state.url,
                onValueChange = viewModel::setUrl,
                label = { Text("Supabase Project URL") },
                placeholder = { Text("https://xxxxxxxxxxxx.supabase.co") },
                singleLine = true,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri),
                modifier = Modifier.fillMaxWidth(),
            )
            OutlinedTextField(
                value = state.anonKey,
                onValueChange = viewModel::setAnonKey,
                label = { Text("Anon Key") },
                placeholder = { Text("eyJhbGciOi...") },
                singleLine = true,
                visualTransformation = PasswordVisualTransformation(),
                modifier = Modifier.fillMaxWidth(),
            )

            Spacer(Modifier.height(8.dp))

            val result = state.testResult
            if (result != null) {
                val msg = when (result) {
                    is SetupViewModel.TestResult.Success -> "Connection OK"
                    is SetupViewModel.TestResult.Failure -> "Failed: ${result.message}"
                }
                val color = when (result) {
                    is SetupViewModel.TestResult.Success -> MaterialTheme.colorScheme.primary
                    is SetupViewModel.TestResult.Failure -> MaterialTheme.colorScheme.error
                }
                Text(msg, color = color, style = MaterialTheme.typography.bodyMedium)
            }

            OutlinedButton(
                onClick = { viewModel.test() },
                enabled = !state.testing,
                modifier = Modifier.fillMaxWidth(),
            ) {
                if (state.testing) {
                    CircularProgressIndicator(
                        modifier = Modifier.height(18.dp),
                        strokeWidth = 2.dp,
                    )
                } else {
                    Text("Test Connection")
                }
            }

            Button(
                onClick = { viewModel.saveAndFinish(onComplete) },
                enabled = !state.saving && state.url.isNotBlank() && state.anonKey.isNotBlank(),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text("Save & Continue")
            }

            Spacer(Modifier.height(12.dp))

            Text(
                text = "For authorized private/business use only. You are solely responsible for complying with WhatsApp's Terms of Service and for obtaining the recipient's consent before sending messages.",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.align(Alignment.Start),
            )
        }
    }
}
