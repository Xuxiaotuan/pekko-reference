package cn.xuyinyin.magic.cdc.config

import cn.xuyinyin.magic.testkit.STSpec

import java.nio.charset.StandardCharsets
import java.nio.file.{Files, Path, Paths}
import scala.jdk.CollectionConverters._

/**
 * Cluster Bootstrap must be able to discover **both** roles from **one** Service name.
 *
 * The defect this pins down (2026-12-10): capture hosts only a Sharding *proxy* for role `"worker"`, so its
 * cluster needs a `worker`-role member before a coordinator can exist. Both roles were pointed at
 * `pekko-cdc-worker-headless`, which by construction only ever returns worker pods. The dependency was
 * therefore one-directional — capture could find workers, workers could never find capture — and Cluster
 * Bootstrap does not re-run once a node is a member. Replacing every worker left capture on a cluster whose
 * `worker` role count was zero, permanently: 3,980 `No coordinator found` warnings and every wake buffered
 * forever, with the control plane still reporting `CAPTURE_READY` and no failure code.
 *
 * The invariant is cheap to state and cheap to check, so it is a test rather than a comment: whichever side
 * survives a rollout, the restarting side must be able to find the other. A comment would be believed with
 * the authority of code (this repository has already paid for that once); a test fails.
 */
class ClusterDiscoverySymmetrySpec extends STSpec {

  private def deployDir: Path = {
    val fromCwd = Iterator
      .iterate(Paths.get("").toAbsolutePath)(_.getParent)
      .takeWhile(_ != null)
      .map(_.resolve("support/deploy/kubernetes/cdc-runtime"))
      .find(Files.isDirectory(_))
    fromCwd.getOrElse(fail("cannot locate support/deploy/kubernetes/cdc-runtime from the test working directory"))
  }

  private def read(name: String): String =
    new String(Files.readAllBytes(deployDir.resolve(name)), StandardCharsets.UTF_8)

  private val roleConfs = Seq("application-cdc-worker.conf", "application-cdc-runtime.conf")

  private def serviceNameOf(conf: String): String = {
    val text = read(conf)
    val m = """service-name\s*=\s*"([^"]+)"""".r.findAllMatchIn(text).toList
    withClue(s"$conf must declare exactly one contact-point-discovery.service-name: ") {
      m.size shouldBe 1
    }
    m.head.group(1)
  }

  /** The single Service manifest that selects `pekko-cdc-cluster: "true"`. */
  private def clusterService(): (String, String) = {
    val hits = Files
      .list(deployDir)
      .iterator()
      .asScala
      .filter(p => p.getFileName.toString.endsWith("-service.yaml"))
      .map(p => p.getFileName.toString -> read(p.getFileName.toString))
      .filter(_._2.contains("pekko-cdc-cluster"))
      .toList
    withClue("exactly one Service must select both roles; two role-specific Services is what broke this: ") {
      hits.size shouldBe 1
    }
    hits.head
  }

  "cluster discovery" should {
    "use one shared Service name for every role" in {
      val names = roleConfs.map(serviceNameOf).distinct
      withClue("roles with different service-names cannot be discovered from each other: ") {
        names.size shouldBe 1
      }
    }

    "point that name at a headless Service that selects both roles" in {
      val shared        = serviceNameOf(roleConfs.head)
      val (file, text)  = clusterService()
      withClue(s"$file declares metadata.name that must equal the configured service-name: ") {
        text should include(s"name: $shared")
      }
      // Headless: without this the lookup resolves the Service's ClusterIP, i.e. one address for the whole
      // deployment rather than one per pod, and every pod would try to join itself.
      withClue(s"$file must be headless: ") {
        text should include("clusterIP: None")
      }
      withClue(s"$file must publish not-ready addresses, otherwise a bootstrapping pod is invisible to its peers: ") {
        text should include("publishNotReadyAddresses: true")
      }
      withClue(s"$file must expose the artery port the cluster actually binds: ") {
        text should include("port: 2551")
      }
    }

    "label every role's pods with the selector of that Service" in {
      val (file, text) = clusterService()
      val labelLine    = """(pekko-cdc-cluster)\s*:\s*"?(true)"?""".r
      val selectorValue = labelLine.findFirstMatchIn(text).map(_.group(2)) match {
        case Some(v) => v
        case None    => fail(s"$file has no pekko-cdc-cluster selector")
      }
      Seq("worker-deployment.yaml", "capture-deployment.yaml").foreach { dep =>
        val depText = read(dep)
        withClue(s"$dep pod template must carry pekko-cdc-cluster=$selectorValue or the shared Service selects it not: ") {
          depText should include(s"""pekko-cdc-cluster: "$selectorValue"""")
        }
        // It must be on the pod template, not only on the Deployment's own metadata: a label on the
        // Deployment object is not inherited by the pods and would satisfy a naive grep while breaking
        // discovery entirely.
        val templateSection = depText.split("""\n\s{4}spec:""").headOption.getOrElse("")
        withClue(s"$dep must set the label inside spec.template.metadata.labels: ") {
          templateSection should include("pekko-cdc-cluster")
        }
      }
    }
  }
}
