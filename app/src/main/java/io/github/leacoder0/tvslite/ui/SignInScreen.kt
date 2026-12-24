package io.github.leacoder0.tvslite.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import io.github.leacoder0.tvslite.cloud.CloudRepository
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

private const val OTP_LENGTH = 6
private const val RESEND_SECONDS = 30
private val INDIAN_MOBILE = Regex("^[6-9][0-9]{9}$")

@Composable
fun SignInScreen(onSignedIn: () -> Unit, onSkip: () -> Unit) {
    val scope = rememberCoroutineScope()
    var mobile by rememberSaveable { mutableStateOf("") }
    var otp by rememberSaveable { mutableStateOf("") }
    var otpSent by rememberSaveable { mutableStateOf(false) }
    var loading by rememberSaveable { mutableStateOf(false) }
    var error by rememberSaveable { mutableStateOf<String?>(null) }
    var resendIn by rememberSaveable { mutableIntStateOf(0) }

    val mobileValid = INDIAN_MOBILE.matches(mobile)
    val otpValid = otp.length == OTP_LENGTH

    LaunchedEffect(otpSent, resendIn > 0) {
        while (resendIn > 0) {
            delay(1_000)
            resendIn--
        }
    }

    fun sendOtp() {
        if (!mobileValid || loading) return
        loading = true
        error = null
        scope.launch {
            CloudRepository.requestOtp(mobile)
                .onSuccess {
                    otpSent = true
                    otp = ""
                    resendIn = RESEND_SECONDS
                }
                .onFailure { error = it.message ?: "Could not send OTP" }
            loading = false
        }
    }

    fun verify() {
        if (!otpValid || loading) return
        loading = true
        error = null
        scope.launch {
            CloudRepository.verifyOtp(mobile, otp)
                .onSuccess { onSignedIn() }
                .onFailure { error = it.message ?: "Could not verify OTP" }
            loading = false
        }
    }

    Scaffold { padding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
                .verticalScroll(rememberScrollState())
                .padding(24.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            Text("Sign in to TVS Connect", style = MaterialTheme.typography.headlineSmall)
            Text(
                "Optional. Signing in adds your bike's cloud stats and fills in its Bluetooth " +
                    "address. The live dashboard works without an account.",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )

            OutlinedTextField(
                value = mobile,
                onValueChange = { v ->
                    mobile = v.filter(Char::isDigit).take(10)
                    if (otpSent) {
                        otpSent = false
                        otp = ""
                        resendIn = 0
                    }
                },
                label = { Text("Mobile number") },
                prefix = { Text("+91 ") },
                singleLine = true,
                enabled = !loading,
                isError = mobile.length == 10 && !mobileValid,
                supportingText = {
                    if (mobile.length == 10 && !mobileValid) Text("Enter a valid 10-digit Indian mobile number")
                },
                keyboardOptions = KeyboardOptions(
                    keyboardType = KeyboardType.Phone,
                    imeAction = if (otpSent) ImeAction.Next else ImeAction.Send,
                ),
                keyboardActions = KeyboardActions(onSend = { sendOtp() }),
                modifier = Modifier.fillMaxWidth(),
            )

            if (!otpSent) {
                Button(
                    onClick = ::sendOtp,
                    enabled = mobileValid && !loading,
                    modifier = Modifier.fillMaxWidth(),
                ) { ButtonContent("Send OTP", loading) }
            } else {
                OutlinedTextField(
                    value = otp,
                    onValueChange = { v -> otp = v.filter(Char::isDigit).take(OTP_LENGTH) },
                    label = { Text("OTP") },
                    singleLine = true,
                    enabled = !loading,
                    supportingText = { Text("Sent to +91 $mobile") },
                    keyboardOptions = KeyboardOptions(
                        keyboardType = KeyboardType.NumberPassword,
                        imeAction = ImeAction.Done,
                    ),
                    keyboardActions = KeyboardActions(onDone = { verify() }),
                    modifier = Modifier.fillMaxWidth(),
                )
                Button(
                    onClick = ::verify,
                    enabled = otpValid && !loading,
                    modifier = Modifier.fillMaxWidth(),
                ) { ButtonContent("Verify", loading) }
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.End,
                ) {
                    TextButton(onClick = ::sendOtp, enabled = resendIn == 0 && !loading) {
                        Text(if (resendIn > 0) "Resend OTP in ${resendIn}s" else "Resend OTP")
                    }
                }
            }

            error?.let {
                Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodyMedium)
            }

            TextButton(onClick = onSkip, enabled = !loading, modifier = Modifier.align(Alignment.CenterHorizontally)) {
                Text("Skip for now")
            }
        }
    }
}

@Composable
private fun ButtonContent(label: String, loading: Boolean) {
    if (loading) {
        CircularProgressIndicator(
            modifier = Modifier.size(20.dp),
            strokeWidth = 2.dp,
            color = MaterialTheme.colorScheme.onPrimary,
        )
    } else {
        Text(label)
    }
}
