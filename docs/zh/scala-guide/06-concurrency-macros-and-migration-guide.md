# Scala 深度精讲（六）：并发、元编程宏与生产工程迁移——`Future`、Quoted 宏与 Scala 2.13 ↔ 3 互操作指南

作者：xuyinyin
[总目录](README.md) · [01. 哲学与语法演进](01-scala-philosophy-and-syntax-evolution.md) · [02. ADT 与模式匹配](02-adt-pattern-matching-and-error-handling.md) · [03. 函数式与集合](03-functional-programming-and-collections.md) · [04. 类型系统深潜](04-type-system-variance-and-polymorphism.md) · [05. implicit 到 given/using](05-implicits-to-given-using-extension.md) · [06. 并发、宏与迁移](06-concurrency-macros-and-migration-guide.md)

学完语法、ADT、集合、类型系统与上下文抽象之后，真正决定你能不能把 Scala 用在核心生产系统上的，是最后三块硬核工程课题：
1. **标准库 `Future` 并发的经典陷阱**，以及它和 **Apache Pekko / ZIO / Cats Effect** 的协作边界；
2. **Scala 2 实验性反射宏 vs Scala 3 正式稳定的 `inline` + Quoted 宏**；
3. **团队到底该选 Scala 2.13 还是 Scala 3？已有 Scala 2.13 生产代码（如本仓 `pekko-reference`）如何零痛点互操作与迁移？**

---

## 1 `Future` 异步并发：最容易踩中的三个实战坑

Scala 标准库提供了开箱即用的 `scala.concurrent.Future[T]` 与 `Promise[T]`，但新手写出 bug 的概率极高，务必避开这三大陷阱：

### 陷阱一：在 `for` 推导里直接创建 `Future`，把“并发”写成了“串行”！
因为 `Future` 是**热求值（Eager）**的——一旦调用 `Future { ... }` 就立刻提交线程池执行，而 `for` 推导会脱糖成嵌套 `flatMap`：

```scala
// ❌ 错误写法：f2 要等 f1 彻底执行完才开始启动（总耗时 = T1 + T2）！
val slow = for {
  a <- fetchUserAsync(uid)    // 耗时 200ms
  b <- fetchOrdersAsync(uid)  // 200ms 后才开始，再耗 300ms => 共 500ms!
} yield (a, b)

// ✅ 正确写法：先在 for 外面同时启动两个 Future，再在 for 里聚合（总耗时 = max(200, 300) = 300ms）！
val userF   = fetchUserAsync(uid)
val ordersF = fetchOrdersAsync(uid)
val fast = for {
  a <- userF
  b <- ordersF
} yield (a, b)
```

### 陷阱二：把阻塞 JDBC 扔进 `ExecutionContext.Implicits.global`
`ExecutionContext.global` 是与 CPU 核数绑定的全局 `ForkJoinPool`。如果往里面塞同步阻塞 JDBC 调用：
- 就算外面套了 `scala.concurrent.blocking { ... }`，也只适合偶发阻塞（过度膨胀 ManagedBlocker 会产生几百条线程）；
- **生产铁律**：阻塞 I/O 永远使用**独立定长 `ThreadPoolExecutor` 构造的专用 `ExecutionContext`**（如本仓 `cdc-graph-blocking`），把 CPU 密集型与 I/O 阻塞型彻底隔离！

### 陷阱三：什么时候该超越裸 `Future`？
`Future` 不支持**结构化取消（Cancellation）**、**内建背压**、**多节点状态持久化**和**引用透明（Referential Transparency）**。当你的系统进入复杂并发领域时，Scala 生态给出了三条成熟进阶路线：
- **有状态分布式实体 & 背压流管道** → **Apache Pekko**（Typed Actor / Cluster Sharding / Streams，详见本仓另外两套专栏）；
- **纯函数式副作用系统（IO Monad + Fiber 协程）** → **ZIO** 或 **Cats Effect (Typelevel)**（惰性描述副作用、原生 Fiber 取消与资源安全 `Resource / Scope`）。

---

## 2 元编程大换血：Scala 2 反射宏 → Scala 3 `inline` + Quoted 宏

在 Scala 2 时代，宏（`scala.reflect.macros`）一直被标记为 `experimental`——因为它直接暴露 `scalac` 编译器内部极其晦涩的 AST 结构，写一个宏像在拆炸弹，且跨版本极易报废。

**Scala 3 彻底重写了整套元编程体系，按能力从轻到重分为三层（90% 的场景只需第 1 层 `inline`！）**：

```mermaid
flowchart TB
    L1["第 1 层：inline / transparent inline (零宏！)<br/>编译期常量折叠、条件裁剪、零开销日志/断言、Mirror 自动派生"]
    L2["第 2 层：Quoted 宏 ('{ expr } 与 ${ splice })<br/>类型安全的代码拼装与编译期静态检查"]
    L3["第 3 层：TASTy Reflect (scala.quoted.quotes.reflect)<br/>仅在极少数需要深度检查/构造复杂 AST 时使用"]
    L1 -->|"不够用再升级"| L2 -->|"不够用再升级"| L3
```

### Scala 3 `inline` 零开销实战示例
```scala
// Scala 3：编译期直接内联展开！当 debugEnabled == false 时，msg 字符串拼接代码根本不会出现在字节码里！
inline val DebugEnabled = false

inline def logDebug(inline msg: => String): Unit =
  inline if DebugEnabled then println(msg)
  else ()
```

### Scala 3 类型安全 Quoted 宏（`'{ ... }` 报价 + `${ ... }` 拼接）
```scala
import scala.quoted.*

// 编译期检查正则是否合法：写错正则直接编译失败，而不是等到线上半夜抛 PatternSyntaxException！
inline def regex(inline pattern: String): scala.util.matching.Regex =
  ${ regexImpl('pattern) }

private def regexImpl(patternExpr: Expr[String])(using Quotes): Expr[scala.util.matching.Regex] =
  val pat = patternExpr.valueOrAbort
  try java.util.regex.Pattern.compile(pat)
  catch case e: Exception => quotes.reflect.report.errorAndAbort(s"Invalid regex '$pat': ${e.getMessage}")
  '{ new scala.util.matching.Regex(${ Expr(pat) }) }
```
对比 Scala 2 动辄几百行的 `c.universe.Quasiquotes` 与手工 `Tree` 拼接，Scala 3 的 Quoted 宏**自带完整的类型安全检查（Multi-Stage Programming）**，再也不会拼出运行时炸毁 JVM 字节码校验器的非法 AST！

---

## 3 Scala 2.13 ↔ Scala 3 生产互操作与平滑迁移实战指南

很多团队担心：“生态里还有不少 Scala 2.13 发布的库，我现在上 Scala 3 会不会找不到依赖？”

### 3.1 颠覆认知的事实：Scala 3 可以直接依赖 Scala 2.13 的 JAR！
得益于 **TASTy 与共同的 2.13 标准库**，在 `build.sbt` 里，一个 **Scala 3 项目可以直接使用 `CrossVersion.for3Use2_13` 无缝调用 Scala 2.13 编译的库**（而且 Apache Pekko 1.1.x 本身就**同时原生发布了 Scala 2.13 和 Scala 3.3 LTS 双版本产物**！）：

```scala
// build.sbt —— Scala 3 项目中引用尚未发布 Scala 3 版本的 2.13 遗留库
scalaVersion := "3.3.4" // 推荐使用 Scala 3.3 LTS 长期支持版！

libraryDependencies ++= Seq(
  "org.apache.pekko" %% "pekko-actor-typed" % "1.1.3", // 原生支持 Scala 3!
  ("com.example"     %% "legacy-213-lib"    % "1.0.0").cross(CrossVersion.for3Use2_13)
)
```
> **唯一限制**：如果那个 Scala 2.13 遗留库内部暴露了 **Scala 2 宏 API**，Scala 3 无法展开 Scala 2 宏，必须等待该库升级或用 Scala 3 替代库（如 JSON 用 `circe` / `zio-json` / `pekko-serialization-jackson`，均已原生支持 Scala 3）。

### 3.2 大型 Scala 2.13 项目平滑迁移 Scala 3 的四步路线图
如果你手里已经有一套像 `pekko-reference` 这样的中大型 Scala 2.13 生产代码，按这四步可以零惊险完成升级：
1. **升级到最新 Scala 2.13.x 并开启 `-Xsource:3`**：在不切换编译器的前提下，提前在 2.13 时代修复与 Scala 3 冲突的语法隐患；
2. **清理三类已移除的 Scala 2 历史包袱**：
   - 替换 Scala 2 反射宏（转向 `inline` / Quoted 宏或 `derives`）；
   - 删除 `procedure syntax`（`def foo() { ... }` → `def foo(): Unit = { ... }`）、`early definitions` 与 `XML literals`；
   - 给所有公开隐式方法/字段补全显式返回类型（Scala 3 强制要求 `given` / 隐式定义显式标明返回类型）；
3. **借助编译器自动改写**：切到 Scala 3.3 LTS 后，临时加上 `scalacOptions ++= Seq("-source:3.0-migration", "-rewrite")`，编译器会自动把大量旧通配符 `_`、旧可变参数 `: _*`、旧控制语句直接改写成规范 Scala 3 语法！
4. **多模块逐个迁移**：利用 **Scala 2.13 ↔ Scala 3 双向二进制兼容**（`2.13` 也能靠 `-Ytasty-reader` 读 Scala 3 模块），大型仓库甚至可以**按 SBT 子模块逐个从底向上迁移**（先迁 `common` → `storage` → `capture / worker`），不必一次性停工大重写！

### 3.3 2026 年工程选型直白建议
- **全新立项（Apache Pekko / ZIO / Typelevel / 通用后端）**：**直接选 Scala 3.3 LTS（或最新 3.x）**——`enum`、Union、`opaque type`、`given / using / extension`、Quoted 宏与更好的报错体验全是降维打击；
- **强依赖 Apache Spark 3.x / 既有大型 2.13 生产基座（如本仓 `pekko-reference`）**：继续稳守 **Scala 2.13.12+** 完全没问题（享受与 JDK 17/21、Pekko 1.1.3 的零摩擦生态稳定），待上游全链路就绪后按上述四步平滑过渡。

---

## 全系列总对照速查卡片（Scala 2.13 vs Scala 3）

| 维度 | Scala 2.13 | Scala 3（Dotty / 3.3 LTS） |
| --- | --- | --- |
| **理论底座与产物** | `scalac` → `.class` | **DOT 演算** → `.class` + **`.tasty`**（长周期二进制兼容） |
| **代码块风格** | 大括号 `{ ... }` | 大括号或可选缩进（`then / do / end`） |
| **ADT 与枚举** | `sealed trait` + `case class`（避开 `Enumeration`） | 原生 **`enum`** + **Union `A \| B`** + **Intersection `A & B`** |
| **零开销新类型** | `extends AnyVal`（泛型下易装箱） | **`opaque type`**（彻底零装箱） |
| **Trait 初始化** | 不可带参，依赖 `lazy val` | **`trait Foo(x: Int)`** 原生参数 |
| **高阶 Type Lambda** | `({ type L[X] = ... })#L` | **`[X] =>> ...`** + **Match Types** |
| **上下文抽象** | 万能 `implicit` + `implicitly` | **`given` / `using` / `extension` / `Conversion` / `summon` / `derives`** |
| **元编程宏** | 实验性 `scala.reflect` 黑盒宏 | 正式稳定 **`inline` + Quoted (`'{}` / `${}`)** |
| **跨版本互操作** | 2.11/2.12/2.13 互不兼容 | **3.x 间长期兼容，且与 2.13 双向 TASTy 互操作** |

---

至此，你已经同时拥有了 **Scala 语言双代对照（6 篇）** + **Apache Pekko 原理精讲（8 篇）** + **Apache Pekko 生产实战（5 篇）** + **Pekko CDC 存储内核剖析（5 篇）** 整套从语言到底层分布式引擎的完整知识闭环！
