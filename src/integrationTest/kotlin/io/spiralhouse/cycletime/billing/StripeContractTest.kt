package io.spiralhouse.cycletime.billing

import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldStartWith
import java.util.UUID

private val key: String? = System.getenv("STRIPE_TEST_KEY")?.takeIf {
    it.startsWith("sk_test_") || it.startsWith("rk_test_")
}

/**
 * The calls CycleTime makes, against Stripe's real test mode. Runs only when STRIPE_TEST_KEY holds a
 * test key; it creates a customer and a Checkout Session there and charges nothing.
 */
class StripeContractTest : StringSpec({
    "Stripe accepts the price, customer, checkout and subscription calls".config(enabled = key != null) {
        val stripe = StripeClient(key!!)
        stripe.seatPriceId() shouldStartWith "price_"
        val team = UUID.randomUUID().toString()
        val customer = stripe.createCustomer(team, "CycleTime contract test")
        customer shouldStartWith "cus_"
        stripe.createCheckoutUrl(
            customer, team, 2, null, "https://example.com/done", "https://example.com/cancelled"
        ) shouldStartWith "https://"
        stripe.subscriptions(customer) shouldBe emptyList()
    }
})
