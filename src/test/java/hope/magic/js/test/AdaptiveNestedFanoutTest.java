package hope.magic.js.test;

import hope.magic.js.runtime.ChainedCallSite;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

public class AdaptiveNestedFanoutTest {

	@Test
	void explicitPropertyOverridesAdaptiveDefault() {
		assertEquals(12, ChainedCallSite.resolveNestedFanoutLimit("12", true));
		assertEquals(12, ChainedCallSite.resolveNestedFanoutLimit("12", false));
		assertEquals(6, ChainedCallSite.resolveNestedFanoutLimit(" 6 ", true));
		assertEquals(0, ChainedCallSite.resolveNestedFanoutLimit("0", false));
	}

	@Test
	void nullOrInvalidPropertyFallsBackToAdaptiveDefault() {
		assertEquals(ChainedCallSite.DEFAULT_GRAAL_NESTED_FANOUT_LIMIT,
		 ChainedCallSite.resolveNestedFanoutLimit(null, true));
		assertEquals(ChainedCallSite.DEFAULT_C2_NESTED_FANOUT_LIMIT,
		 ChainedCallSite.resolveNestedFanoutLimit(null, false));
		assertEquals(ChainedCallSite.DEFAULT_GRAAL_NESTED_FANOUT_LIMIT,
		 ChainedCallSite.resolveNestedFanoutLimit("", true));
		assertEquals(ChainedCallSite.DEFAULT_C2_NESTED_FANOUT_LIMIT,
		 ChainedCallSite.resolveNestedFanoutLimit("not-a-number", false));
	}

	@Test
	void jvmciEnabledPropertyHelperHandlesRealJvmSamples() {
		// Oracle GraalVM 21 (21.0.12+7-LTS-jvmci-23.1-b96) / GraalVM 24+ (24-ea+14-1507) with EnableJVMCI
		assertTrue(ChainedCallSite.isJvmciEnabledProperty("true"));
		assertTrue(ChainedCallSite.isJvmciEnabledProperty("TRUE"));
		// Standard OpenJDK or -XX:-EnableJVMCI
		assertFalse(ChainedCallSite.isJvmciEnabledProperty(null));
		assertFalse(ChainedCallSite.isJvmciEnabledProperty("false"));
		assertFalse(ChainedCallSite.isJvmciEnabledProperty(""));
	}

	@Test
	void staticFieldMatchesCurrentJvmDetectionWhenUnset() {
		if (System.getProperty("magic.js.nested.fanout.limit") == null) {
			int expected = ChainedCallSite.isJvmciCompilerEnabled()
			 ? ChainedCallSite.DEFAULT_GRAAL_NESTED_FANOUT_LIMIT
			 : ChainedCallSite.DEFAULT_C2_NESTED_FANOUT_LIMIT;
			assertEquals(expected, ChainedCallSite.NESTED_FANOUT_LIMIT);
		}
	}
}
