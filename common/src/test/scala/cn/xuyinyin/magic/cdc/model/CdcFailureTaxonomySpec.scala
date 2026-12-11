package cn.xuyinyin.magic.cdc.model

import org.scalatest.matchers.should.Matchers
import org.scalatest.wordspec.AnyWordSpec

import java.nio.file.{Files, Path, Paths}
import scala.jdk.CollectionConverters._

/**
 * The failure taxonomy must be a type, not a string convention.
 *
 * Five incidents share one root cause: classification ran on `getMessage`, so a failure point had to be *remembered*
 * by the matcher, and forgetting cost nothing at compile time.
 *
 *   - `admission_busy` was thrown by five permit pools but listed in no fragment, so six tables cold-started `1/6`
 *     healthy and the other five parked permanently;
 *   - `capture_not_ready` was produced in lower case and matched against upper-case fragments;
 *   - `CAPTURE_SUBSCRIPTION_NOT_READY` was the mirror image of the same bug;
 *   - `SCHEMA_NOT_READY` likewise, on a 10,000-table registration;
 *   - `CDC value cannot be converted losslessly for target column b8` was a genuine type mismatch reported as
 *     "unknown", which hid the multi-bit BIT defect from every operator query.
 *
 * All five landed on `unclassified_failure`, which was *also* not retryable, so the fallback of a classifier was
 * simultaneously "stop the table" and "throw away the reason".
 */
class CdcFailureTaxonomySpec extends AnyWordSpec with Matchers {

  "the failure taxonomy" should {

    "derive every code from a case, so a restated literal cannot drift" in {
      val derived = Set(
        ExecutionFailure.CommitUnknown,
        ExecutionFailure.ProgressUnknown,
        ExecutionFailure.Transient,
        ExecutionFailure.ProtocolConflict,
        ExecutionFailure.SchemaIncompatible,
        ExecutionFailure.TargetConflict,
        ExecutionFailure.QuotaExceeded,
        ExecutionFailure.CaptureResyncRequired,
        ExecutionFailure.CaptureNotReady,
        ExecutionFailure.AdmissionBusy,
        ExecutionFailure.ReleaseUnknown,
        ExecutionFailure.BudgetExhausted,
        ExecutionFailure.Interrupted,
        ExecutionFailure.CheckpointRejected,
        ExecutionFailure.Unclassified)

      withClue("every public code constant must be owned by exactly one case: ") {
        derived shouldBe CdcFailure.all.map(_.code).toSet
      }
      withClue("a code must round-trip back to its case: ") {
        CdcFailure.all.foreach(failure => CdcFailure.fromCode(failure.code) shouldBe Some(failure))
      }
    }

    "compute Retryable from the cases instead of maintaining a second list" in {
      // The hand-maintained set is how `admission_busy` shipped as permanent while five pools were throwing it.
      ExecutionFailure.Retryable shouldBe CdcFailure.all.filter(_.retryable).map(_.code).toSet
    }

    "classify the five historical incidents, none of which used to reach a named code" in {
      // 1. a permit pool refusing to admit work
      ExecutionFailure.classify(
        "IllegalStateException: bootstrap active session budget exhausted; leave request in durable scheduler"
      ) shouldBe CdcFailure.AdmissionBusy

      // 2 and 3. the same condition in two different cases
      ExecutionFailure.classify("CdcPlatformException: capture_not_ready") shouldBe CdcFailure.CaptureNotReady
      ExecutionFailure.classify(
        "CaptureAdmissionException: CAPTURE_SUBSCRIPTION_NOT_READY") shouldBe CdcFailure.CaptureNotReady

      // 4. a "not yet" that must not be read as an incompatible schema
      ExecutionFailure.classify("CdcPlatformException: SCHEMA_NOT_READY") shouldBe CdcFailure.Transient

      // 5. a real type mismatch reported as an unknown fault
      ExecutionFailure.classify(
        "IllegalStateException: CDC value cannot be converted losslessly for target column b8"
      ) shouldBe CdcFailure.SchemaIncompatible
    }

    "retry an unrecognised failure, but only within the actor's own budget" in {
      // The fallback used to be non-retryable, which made "I did not recognise this" mean "park forever and keep no
      // reason". Retrying is bounded by `TableActorPolicy.maxTransientRetries`; after that the table parks as
      // `automatic_recovery_exhausted` with the cause preserved. So a wrong guess costs attempts, not a loop.
      CdcFailure.Unclassified.retryable shouldBe true
      ExecutionFailure.Retryable should contain(ExecutionFailure.Unclassified)
      ExecutionFailure.Retryable should not contain ExecutionFailure.BudgetExhausted
    }

    "keep genuinely terminal conditions terminal" in {
      // A retry cannot fix a type mismatch, a protocol conflict, an owner conflict, a quota wall or a lost floor.
      Vector(
        CdcFailure.SchemaIncompatible,
        CdcFailure.ProtocolConflict,
        CdcFailure.TargetConflict,
        CdcFailure.QuotaExceeded,
        CdcFailure.CaptureResyncRequired,
        CdcFailure.BudgetExhausted).foreach { failure =>
        withClue(s"${failure.code} must stay terminal: ") {
          failure.retryable shouldBe false
        }
      }
    }

    "own every code that the production sources emit" in {
      // This is the check that would have caught incident 1 through 5 at compile time. It scans for the literal
      // strings passed to `ExecutionFailure(...)` and asserts each one names a case. Anything that only exists as a
      // string - the shape all five incidents took - fails here.
      val root  = Paths.get(sys.props.getOrElse("user.dir", ".")).toAbsolutePath
      val codes = emittedCodes(root)
      withClue("the scan found no literal codes, so it is not guarding anything: ") {
        codes should not be empty
      }
      codes.foreach { code =>
        withClue(s"emitted failure code '$code' is not owned by any CdcFailure case: ") {
          CdcFailure.fromCode(code) should not be empty
        }
      }
    }
  }

  /** Literal codes in `ExecutionFailure("<literal>", ...)` or `ExecutionFailure(ExecutionFailure.X, ...)` positions. */
  private def emittedCodes(root: Path): Set[String] = {
    val modules = Vector("common", "capture", "worker", "iceberg")
    // `[a-z0-9_]+` on purpose: a narrower `[a-z_]+` silently skipped any code containing a digit, so a literal
    // like "checkpoint_rejected_v1" would have slipped past the guard that exists to catch exactly that shape.
    val literal = """ExecutionFailure\(\s*"([a-z0-9_]+)"""".r
    val named   = """ExecutionFailure\(\s*ExecutionFailure\.([A-Za-z]+)""".r
    val files = modules.flatMap { module =>
      val base = root.resolve(module).resolve("src/main/scala")
      if (Files.isDirectory(base))
        Files.walk(base).iterator().asScala.filter(p => p.toString.endsWith(".scala")).toVector
      else Vector.empty
    }
    val found = Set.newBuilder[String]
    files.foreach { path =>
      val text = new String(Files.readAllBytes(path), "UTF-8")
      literal.findAllMatchIn(text).foreach(m => found += m.group(1))
      named.findAllMatchIn(text).foreach { m =>
        // Resolve the constant; a name that does not exist would not compile anyway, so this is a safety net.
        val resolved = m.group(1) match {
          case "CommitUnknown"         => Some(ExecutionFailure.CommitUnknown)
          case "ProgressUnknown"       => Some(ExecutionFailure.ProgressUnknown)
          case "Transient"             => Some(ExecutionFailure.Transient)
          case "ProtocolConflict"      => Some(ExecutionFailure.ProtocolConflict)
          case "SchemaIncompatible"    => Some(ExecutionFailure.SchemaIncompatible)
          case "TargetConflict"        => Some(ExecutionFailure.TargetConflict)
          case "QuotaExceeded"         => Some(ExecutionFailure.QuotaExceeded)
          case "CaptureResyncRequired" => Some(ExecutionFailure.CaptureResyncRequired)
          case "CaptureNotReady"       => Some(ExecutionFailure.CaptureNotReady)
          case "AdmissionBusy"         => Some(ExecutionFailure.AdmissionBusy)
          case "ReleaseUnknown"        => Some(ExecutionFailure.ReleaseUnknown)
          case "BudgetExhausted"       => Some(ExecutionFailure.BudgetExhausted)
          case "Interrupted"           => Some(ExecutionFailure.Interrupted)
          case "CheckpointRejected"    => Some(ExecutionFailure.CheckpointRejected)
          case "Unclassified"          => Some(ExecutionFailure.Unclassified)
          case _                       => None
        }
        resolved.foreach(found += _)
      }
    }
    found.result()
  }
}
