package io.spiralhouse.cycletime.billing

/** Stripe settings. A server without them runs, and its billing pages say payment is not set up. */
class StripeSettings(val secretKey: String, val webhookSecret: String) {
    val testMode: Boolean get() = TEST_PREFIXES.any { secretKey.startsWith(it) }

    override fun toString() = "StripeSettings(testMode=$testMode)"

    companion object {
        private val TEST_PREFIXES = listOf("sk_test_", "rk_test_")
        private val LIVE_PREFIXES = listOf("sk_live_", "rk_live_")

        /**
         * Null when Stripe is not configured. Refuses a half-configured server, an unrecognised key,
         * and a live key unless `CYCLETIME_ALLOW_LIVE_BILLING=true`.
         */
        fun fromEnvironment(env: (String) -> String?): StripeSettings? {
            val key = env("STRIPE_SECRET_KEY")?.trim().orEmpty()
            val webhook = env("STRIPE_WEBHOOK_SECRET")?.trim().orEmpty()
            if (key.isEmpty() && webhook.isEmpty()) return null
            require(key.isNotEmpty() && webhook.isNotEmpty()) {
                "Set both STRIPE_SECRET_KEY and STRIPE_WEBHOOK_SECRET, or neither"
            }
            if (TEST_PREFIXES.none { key.startsWith(it) }) {
                require(LIVE_PREFIXES.any { key.startsWith(it) }) {
                    "STRIPE_SECRET_KEY must be a secret or restricted key (sk_test_... or rk_test_...)"
                }
                require(env("CYCLETIME_ALLOW_LIVE_BILLING")?.trim()?.lowercase() == "true") {
                    "STRIPE_SECRET_KEY is a live key, which would charge real money. Use a test key, or set " +
                        "CYCLETIME_ALLOW_LIVE_BILLING=true to allow real charges"
                }
            }
            return StripeSettings(key, webhook)
        }
    }
}
