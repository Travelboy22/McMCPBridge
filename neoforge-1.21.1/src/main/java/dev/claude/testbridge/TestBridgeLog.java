package dev.claude.testbridge;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

final class TestBridgeLog {
	private static final Logger LOG = LoggerFactory.getLogger("testbridge");

	static void info(String s) {
		LOG.info(s);
	}

	static void error(String s, Throwable t) {
		LOG.error(s, t);
	}
}
