package com.phanoos.hoshyardashcam

import org.junit.AssumptionViolatedException
import org.junit.rules.TestRule
import org.junit.runner.Description
import org.junit.runners.model.Statement

/** A test that needs a port this computer keeps for itself is reported as skipped, not as failed. */
internal class SkipReservedPorts : TestRule {
    override fun apply(base: Statement, description: Description) = object : Statement() {
        override fun evaluate() = try {
            base.evaluate()
        } catch (e: PortReserved) {
            throw AssumptionViolatedException(e.message)
        }
    }
}