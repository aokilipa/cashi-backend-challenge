package com.example.fees.infra

import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/** Runtime settings from the environment, with defaults that match compose.yaml. */
data class AppConfig(
    val apiPort: Int,
    val sdkPort: Int,
    val ingressUrl: String,
    val waitBudget: Duration,
) {
    companion object {
        fun fromEnv(env: Map<String, String> = System.getenv()) = AppConfig(
            apiPort = env["FEE_API_PORT"]?.toInt() ?: 8081,
            sdkPort = env["FEE_SDK_PORT"]?.toInt() ?: 9080,
            ingressUrl = env["RESTATE_INGRESS_URL"] ?: "http://localhost:8080",
            waitBudget = (env["FEE_WAIT_BUDGET_SECONDS"]?.toLong() ?: 10L).seconds,
        )
    }
}
