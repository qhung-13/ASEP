package deliveryapi

import "testing"

func TestPricingContinuationCannotUseCallerUIDLabelsOrCheckout(t *testing.T) {
	for _, status := range []string{"", "Uid:\t0\t0\t0\t0\n", "Uid:\t990\t990\t994\t990\n", "Uid:\t990\t990\t990\n"} {
		if pricingUIDsMatch([]byte(status), 990) {
			t.Fatal("mixed/root/missing kernel IDs accepted")
		}
	}
	if !pricingUIDsMatch([]byte("Name:\tfixture\nUid:\t990\t990\t990\t990\n"), 990) {
		t.Fatal("valid kernel identity rejected")
	}
	if RunPricingContinuation("pricing-review-status") == nil {
		t.Fatal("checkout acquired installed status capability")
	}
	if RunProtectedPricing(t.Context()) == nil {
		t.Fatal("checkout started a protected listener")
	}
}
