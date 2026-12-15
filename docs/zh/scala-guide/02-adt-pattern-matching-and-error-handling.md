# Scala 深度精讲（二）：代数数据类型（ADT）与模式匹配——从 `sealed trait` 到 Scala 3 `enum`、Union 与 Opaque Type

作者：xuyinyin
[总目录](README.md) · [01. 哲学与语法演进](01-scala-philosophy-and-syntax-evolution.md) · [02. ADT 与模式匹配](02-adt-pattern-matching-and-error-handling.md) · [03. 函数式与集合](03-functional-programming-and-collections.md) · [04. 类型系统深潜](04-type-system-variance-and-polymorphism.md) · [05. implicit 到 given/using](05-implicits-to-given-using-extension.md) · [06. 并发、宏与迁移](06-concurrency-macros-and-migration-guide.md)

在分布式状态机与协议引擎工程中，绝大多数线上逻辑故障并非源于算法复杂度，而是源于**“非法状态组合被静默构造出来并流传到了下游”**——例如一张处于 `PAUSED` 状态的 CDC 同步表竟然携带着活跃的 `highWatermark`，或者一个 `userId` 被不小心传给了接收 `tableId` 的分片路由函数。

写好 Scala 的第一条架构原则就是：**让非法状态在类型系统中根本无法被构造出来（Make Illegal States Unrepresentable）**。实现这一原则的核心工具链由四部分咬合而成：**代数数据类型（ADT）**、**编译期穷尽模式匹配与零装箱提取器**、**Scala 3 的并集/交集与不透明类型**，以及**显式可组合的函数式错误处理体系**。

## 0 核心结论

在进入底层字节码、决策树算法与内存布局解剖之前，先用对照表锁定 Scala 2.13 与 Scala 3 在数据建模与错误处理上的核心代际演进：

| 建模与容错维度 | Scala 2.13 惯用方案与局限 | Scala 3 现代方案与底层跃迁 |
| --- | --- | --- |
| **有限状态 / 协议分支（和类型）** | `sealed trait` + `final case class/object`（样板繁琐；老 `Enumeration` 存在擦除缺陷） | 一等公民 **`enum`**（原生支持简单枚举、参数化 ADT、协变枚举、GADT、`java.lang.Enum` 互操作，自带 `$values` 数组与 `ordinal` 索引） |
| **模式匹配提取器开销** | 标准 `unapply` 返回 `Option[TupleN]`，热路径高频触发堆分配与 GC | **Name-Based Pattern Matching**（`isEmpty`/`get` 零装箱协议）+ `Product` 直出，消除 `Some`/`Tuple` 分配 |
| **零包装临时多类型返回** | 嵌套 `Either[A, Either[B, C]]`（每次构造分配堆对象盒） | **Union Type `A \| B`**（直接持值、零包装盒、满足交换律与结合律） |
| **多能力类型约束** | `A with B`（依赖线性化顺序，**不满足交换律**） | **Intersection Type `A & B`**（严格满足交换律 `A & B =:= B & A`） |
| **零开销强类型领域包装** | `class Id(val v: Long) extends AnyVal`（进泛型集合/数组/`Option`/匹配时强制装箱退化） | **`opaque type Id = Long`**（编译期严格隔离，运行期 100% 原生 `long` / `long[]`，彻底零堆分配） |
| **强类型早返回与错误传播** | 深度嵌套 `Either` `for`-comprehension，或非局部 `return`（抛出 `NonLocalReturnControl`） | **`scala.util.boundary` / `break`**（无栈追踪轻量跳转 + 直接风格强类型错误短路） |

---

## 1 代数数据类型（ADT）的数学本质与状态机建模实战

### 1.1 基数代数（Cardinality Algebra）：为什么“宽表 DTO”天生滋生 Bug？

“代数数据类型”并非故弄玄虚的学院名词，它的字面意思就是**类型可以像中学代数里的自然数一样做乘法与加法运算**，其对应的数学量被称为类型的**基数（Cardinality，即该类型所有可能合法取值的总数，记作 $|T|$）**：

1. **基础常元与零元、单位元**：
   - 底类型 `Nothing` 没有任何合法值：$|Nothing| = 0$（加法单位元、乘法零元）；
   - `Unit` 只有一个唯一值 `()`：$|Unit| = 1$（乘法单位元）；
   - `Boolean` 有 `true` 和 `false`：$|Boolean| = 2$；
   - `Byte` 有 256 个值：$|Byte| = 2^8$，`Int` 有 $2^{32}$ 个值。
2. **积类型（Product Type，“且 / AND”）**：`case class` 与元组 `TupleN` 把多个字段组合在一起，可能取值数等于各字段基数的**乘积**：
   $$|A \times B| = |A| \cdot |B|$$
   例如 `case class Flags(active: Boolean, isDdl: Boolean, compressed: Boolean)` 的基数为 $2 \times 2 \times 2 = 8$。
3. **和类型（Sum Type，“或 / OR”）**：`sealed trait` 或 `enum` 表示值只能取有限几个互斥分支之一，可能取值数等于各分支基数的**总和**：
   $$|A + B| = |A| + |B|$$
   最简单的和类型是 `Option[A] = Some(a: A) | None`，其基数恰好是 $|A| + 1$；`Either[E, A]` 的基数则是 $|E| + |A|$。
4. **指数类型（Function Type）**：从 `A` 到 `B` 的纯函数类型 `A => B`，其不同映射的总数为 $|B|^{|A|}$。

**基数代数如何直接指导架构设计？**
来看一个分布式 CDC 引擎里极其常见的反面教材——用传统 Java/平铺宽表 DTO 表示一张同步表的运行状态：

```scala
// 反面教材：平铺积类型 DTO，制造出海量非法状态组合！
final case class FlatTableState(
  phase: String,                    // "BOOTSTRAP" | "CATCHUP" | "STREAMING" | "PAUSED" | "FAILED"
  snapshotSplitIndex: Option[Int],  // 仅 Bootstrap 有效
  lowWatermark: Option[Long],       // 仅 Bootstrap / Catchup 有效
  highWatermark: Option[Long],      // 仅 Catchup 有效
  committedLsn: Option[Long],       // Streaming / Paused 有效
  pauseReason: Option[String],      // 仅 Paused 有效
  errorCode: Option[Int],           // 仅 Failed 有效
  retryCount: Int                   // 仅 Failed 有效
)
```

用基数代数一算便触目惊心：哪怕只看 6 个 `Option` 字段“是否存在”的布尔组合（不计内部取值），配合 5 个 `phase` 字符串（实际上 `String` 基数近乎无穷），光是“字段有无”的合法+非法形态就有 $5 \times 2^6 = 320$ 种，而业务上**真正合法的形态只有 5 种**！剩下的 315 种全是非法状态（比如 `phase == "STREAMING"` 但 `committedLsn == None` 且 `pauseReason == Some("oom")`）。为了防范这 315 种幽灵状态，开发者被迫在几十个方法里反复写防御性 `require(...)` 和 `.getOrElse(throw ...)`，一旦某处漏检就是深夜 P0 事故。

### 1.2 实战：用 ADT 精准建模 CDC 五态流同步协议

把宽表 DTO 按**和类型（5 个互斥阶段）包裹各自精确的积类型（每阶段必有字段）**重新建模，就能把非法状态空间从 315 种直接压缩到 **0**：

```mermaid
stateDiagram-v2
    [*] --> Bootstrap : InitTable(lowWatermark)
    Bootstrap --> Catchup : SnapshotCompleted(highWatermark)
    Catchup --> Streaming : WatermarkCaughtUp(lsn)
    Streaming --> Paused : PauseRequested(reason)
    Paused --> Streaming : ResumeRequested
    Bootstrap --> Failed : FatalError(code, msg)
    Catchup --> Failed : FatalError(code, msg)
    Streaming --> Failed : FatalError(code, msg)
    Failed --> Bootstrap : ResetAndResync(newLowWatermark)
```

下面用 Scala 3 `enum` 写出类型严格封闭的五态协议与纯函数状态转移器：

```scala
// Scala 3：每个状态仅携带该状态下 100% 必然存在的字段，非法组合在编译期无法构造
enum TableState:
  case Bootstrap(lowWatermark: Long, completedSplits: Int, totalSplits: Int)
  case Catchup(lowWatermark: Long, highWatermark: Long, currentLsn: Long)
  case Streaming(committedLsn: Long, inFlightBatches: Int)
  case Paused(frozenLsn: Long, reason: String, pausedAtMs: Long)
  case Failed(lastKnownLsn: Long, errorCode: Int, message: String, retryCount: Int)

enum TableEvent:
  case SplitFinished(splitId: Int)
  case SnapshotDone(highWatermark: Long)
  case LogApplied(lsn: Long)
  case Pause(reason: String, nowMs: Long)
  case Resume
  case Fault(errorCode: Int, message: String)

final case class IllegalTransition(from: TableState, event: TableEvent)

def transition(state: TableState, event: TableEvent): Either[IllegalTransition, TableState] =
  (state, event) match
    case (TableState.Bootstrap(low, done, total), TableEvent.SplitFinished(_)) if done + 1 < total =>
      Right(TableState.Bootstrap(low, done + 1, total))

    case (TableState.Bootstrap(low, _, _), TableEvent.SnapshotDone(high)) if high >= low =>
      Right(TableState.Catchup(low, high, currentLsn = low))

    case (TableState.Catchup(low, high, _), TableEvent.LogApplied(lsn)) =>
      if lsn >= high then Right(TableState.Streaming(committedLsn = lsn, inFlightBatches = 0))
      else Right(TableState.Catchup(low, high, currentLsn = lsn))

    case (TableState.Streaming(_, inFlight), TableEvent.LogApplied(lsn)) =>
      Right(TableState.Streaming(committedLsn = lsn, inFlightBatches = math.max(0, inFlight - 1)))

    case (TableState.Streaming(lsn, _), TableEvent.Pause(reason, nowMs)) =>
      Right(TableState.Paused(frozenLsn = lsn, reason = reason, pausedAtMs = nowMs))

    case (TableState.Paused(lsn, _, _), TableEvent.Resume) =>
      Right(TableState.Streaming(committedLsn = lsn, inFlightBatches = 0))

    case (st, TableEvent.Fault(code, msg)) =>
      val lastLsn = st match
        case TableState.Bootstrap(low, _, _)    => low
        case TableState.Catchup(_, _, cur)      => cur
        case TableState.Streaming(lsn, _)       => lsn
        case TableState.Paused(lsn, _, _)       => lsn
        case TableState.Failed(lsn, _, _, _)    => lsn
      val retries = st match
        case TableState.Failed(_, _, _, r) => r + 1
        case _                             => 1
      Right(TableState.Failed(lastLsn, code, msg, retries))

    case (st, ev) =>
      Left(IllegalTransition(st, ev))
```

观察上面的 `transition`：进入 `Catchup` 分支时，`lowWatermark` 与 `highWatermark` 是原生的 `Long`，根本不需要对 `Option` 做 `.get` 或判空；进入 `Paused` 分支时，`reason` 必然存在；以后只要给 `TableState` 新增第六个状态（例如 `Draining`），`lastLsn` 里的模式匹配会立刻触发编译器穷尽性告警，逼迫你在上线前补全所有受影响路径。

---

## 2 Scala 2.13 `sealed trait` vs Scala 3 `enum` 字节码与语义解剖

### 2.1 Scala 2.13 的两条旧路：`Enumeration` 为何被彻底拉黑，`sealed trait` 的隐藏细节

在 Scala 2 中，标准库曾提供一个 `scala.Enumeration` 抽象类，但生产工程（包括 Spark、Pekko 与 Typelevel 生态）早已将其全面禁用，原因有三点硬伤：
1. **类型擦除撞签名**：所有枚举值都共享同一个路径依赖基类 `Enumeration#Value`。若两个方法分别重载 `def f(x: Color.Value)` 和 `def f(x: Codec.Value)`，在 JVM 字节码层都被擦除为 `f(Lscala/Enumeration$Value;)V`，直接编译报错；
2. **完全没有穷尽性检查**：`Enumeration` 不是 `sealed` 类型层级，模式匹配漏掉枚举项时编译器一声不吭；
3. **无载荷扩展能力**：无法给不同分支绑定不同字段。

因此，Scala 2.13 的标准 ADT 写法是 **`sealed trait` + 伴生对象内的 `final case class / case object`**：

```scala
// Scala 2.13 最佳实践：注意 extends Product with Serializable！
sealed trait WalCommand extends Product with Serializable
object WalCommand {
  final case class Append(lsn: Long, payload: Array[Byte]) extends WalCommand
  final case class Truncate(toLsn: Long)                   extends WalCommand
  case object Flush                                        extends WalCommand
}
```

**为什么要特意加上 `extends Product with Serializable`？**
这是 Scala 2 资深工程师才知道的 LUB（最小上界，Least Upper Bound）防污染技巧：每个 `case class` 与 `case object` 都会隐式混入 `Product with Serializable`。如果父 `sealed trait WalCommand` 没有声明这两个特质，当你写 `List(WalCommand.Truncate(10L), WalCommand.Flush)` 时，Scala 2 编译器推导出的最小公共父类型竟然不是干净的 `List[WalCommand]`，而是丑陋的 **`List[WalCommand with Product with Serializable]`**，一路污染后续所有方法签名与隐式解析！Scala 3 已从编译器底层优化了 `Product`/`Serializable` 的 LUB 宽化规则（并内置了 `enum` 抽象基类）。

### 2.2 Scala 3 `enum` 的字节码真相、GADT 与 Java 互操作

Scala 3 的 `enum` 绝不仅仅是 `sealed trait` 的缩写，编译器为它在字节码层做了大量精巧优化。

#### 1. 简单枚举（无参变体）的 `$values` 数组与 `ordinal` 优化

```scala
enum AckLevel:
  case None, LeaderOnly, Quorum, AllReplicas
```

通过 `scalac -Xprint:jvm` 反编译可以看到，Scala 3 为 `AckLevel` 生成了：
- 一个 `sealed abstract class AckLevel extends scala.reflect.Enum`（实现了 `ordinal: Int` 与 `productPrefix`）；
- 伴生对象 `AckLevel$` 内部维护静态连续数组 `private val $values: Array[AckLevel]`，按声明顺序在 `<clinit>` 中调用合成工厂 `$new(ordinal: Int, $name: String)` 预分配 4 个单例实例并填入数组；
- 自动暴露三大 $O(1)$ 运行时方法：
  - `AckLevel.values: Array[AckLevel]`（返回 `$values.clone()` 防外部篡改）；
  - `AckLevel.fromOrdinal(i: Int): AckLevel`（直接做数组下标寻址 `$values(i)`，比 `valueOf` 哈希查找快一个数量级，极适合二进制协议里用 1 字节 `byte` 编解码枚举！）；
  - `AckLevel.valueOf(name: String): AckLevel`。

更重要的是，对简单 `enum` 做 `match` 时，编译器直接读取隐藏整型 `x.ordinal`，生成单条 JVM **`tableswitch`** 指令完成 $O(1)$ 跳转表分派，无需多次 `instanceof` 类型判断！

#### 2. 协变枚举与 GADT（广义代数数据类型）类型细化

`enum` 支持带类型参数、显式型变标注（`+A` / `-A`），以及各分支继承父类型不同特化实例的 **GADT（Generalized Algebraic Data Types）**：

```scala
// 1) 协变参数化枚举：注意 None 分支自动继承 EvalResult[Nothing]
enum EvalResult[+A]:
  case Ready(value: A, latencyNs: Long)
  case Pending

// 2) GADT：每个分支将外层类型参数 A 精确锁定为具体类型（如 Long 或 Boolean）
enum PredicateExpr[A]:
  case ConstLong(value: Long)                                      extends PredicateExpr[Long]
  case ColumnLong(name: String)                                    extends PredicateExpr[Long]
  case Add(left: PredicateExpr[Long], right: PredicateExpr[Long])  extends PredicateExpr[Long]
  case Gt(left: PredicateExpr[Long], right: PredicateExpr[Long])   extends PredicateExpr[Boolean]
  case And(left: PredicateExpr[Boolean], right: PredicateExpr[Boolean]) extends PredicateExpr[Boolean]

// 在 match 分支中，Scala 3 编译器自动执行 GADT Type Refinement（类型细化）！
def eval[A](expr: PredicateExpr[A], row: Map[String, Long]): A = expr match
  case PredicateExpr.ConstLong(v)  => v                                   // 此分支内编译器证明 A =:= Long
  case PredicateExpr.ColumnLong(c) => row.getOrElse(c, 0L)                // A =:= Long
  case PredicateExpr.Add(l, r)     => eval(l, row) + eval(r, row)         // A =:= Long
  case PredicateExpr.Gt(l, r)      => eval(l, row) > eval(r, row)         // A =:= Boolean
  case PredicateExpr.And(l, r)     => eval(l, row) && eval(r, row)        // A =:= Boolean
```

在 Scala 2 中，GADT 的类型细化常常在嵌套模式或泛型边界下失效，需要写晦涩的 `=:=` 证据传递；Scala 3 基于 DOT 演算的类型约束求解器原生内置了完备的 GADT 约束推理，上面 `eval` 函数全程零类型强转、零运行期装箱错乱，直接通过编译期证明。

#### 3. Java `java.lang.Enum` 原生互操作

当 Scala 3 模块需要把枚举暴露给 Java 调用方（或集成 Jackson、Netty、gRPC 等依赖 `java.lang.Enum` 反射的 Java 框架）时，只需显式声明继承 `java.lang.Enum[Self]`：

```scala
enum CompressionCodec(val magicByte: Byte) extends java.lang.Enum[CompressionCodec]:
  case None extends CompressionCodec(0.toByte)
  case Lz4  extends CompressionCodec(1.toByte)
  case Zstd extends CompressionCodec(2.toByte)
```

此时生成的字节码标记为 JVM 原生 `ACC_ENUM` 标志（`public final enum CompressionCodec extends java.lang.Enum<CompressionCodec>`），Java 代码可以直接在 `switch (codec)` 语句中使用，并支持 `EnumSet.of(CompressionCodec.Lz4, CompressionCodec.Zstd)` 零开销位集存储。限制也很明确：与 Java 规范一致，继承 `java.lang.Enum` 的枚举只能是无类型参数的简单常量集，不能包含带独立构造参数的 `case class` 变体。

---

## 3 模式匹配编译内核：决策树、`unapply` 协议与穷尽性算法

模式匹配是 Scala 最常用的控制流，但在每秒吞吐百万条事件的热路径上，如果不了解编译器底层如何翻译 `match` 与 `unapply`，极易写出隐蔽的 GC 杀手或静默失效的穷尽性检查。

### 3.1 从 `match` 到 JVM `tableswitch` / `lookupswitch` 与决策树（Decision Tree）

`scalac`（及 `dotc`）的模式匹配编译器（PatMat）并不是傻瓜式地把每个 `case` 顺序翻成一串 `if-else`。根据匹配目标的类型形态，它会走两条截然不同的代码生成路径：

1. **常量整型 / 字符 / 简单枚举 `ordinal` 匹配 → JVM 跳转表指令**：
   - 当分支常量密集连续（如 `0, 1, 2, 3, 4`）时，编译为 **`tableswitch`**（$O(1)$ 查表直接计算字节码偏移跳转）；
   - 当分支常量稀疏（如协议魔数 `0x01, 0x10, 0xFF, 0x7F00`）时，编译为 **`lookupswitch`**（$O(\log K)$ 二分查找）。
   - **实战技巧 `@scala.annotation.switch`**：在协议帧操作码（Opcode）分发等性能热点上，给 `match` 表达式加上 `@switch` 注解：
     ```scala
     import scala.annotation.switch

     def decodeOp(opcode: Int): String = (opcode: @switch) match
       case 1 => "INSERT"
       case 2 => "UPDATE"
       case 3 => "DELETE"
       case 4 => "DDL"
       case _ => "UNKNOWN"
     ```
     如果不小心在其中一个分支里加了 Guard 守卫条件、提取器或非编译期常量变量（例如把 `val insertOp = 1` 忘了加 `final`），导致编译器被迫退化为线性 `if-else` 链，加上 `@switch` 后编译器会在编译期立刻发出明确警告！
2. **嵌套 ADT 与结构解构匹配 → 最小化决策树（Decision Tree / DAG）**：
   对于 `(state, event) match { ... }` 这类嵌套结构匹配，编译器首先将模式矩阵规范化，按列测试代价和区分度构造一棵共享公共前缀测试的**决策树**——相同的 `instanceof` 检查和字段读取只执行一次，直接跳转到命中分支，避免同一字段被反复测试或解构。

### 3.2 提取器 `unapply` 的 4 种底层协议与 Scala 3 零装箱革命

自定义提取器让任意非 `case class` 类型（如字节缓冲区、正则表达式、位压缩整型）都能参与优雅的 `match` 解构。然而在 **Scala 2** 中，最经典的 `unapply` 签名潜藏着严重的性能陷阱：

```scala
// Scala 2 传统多值提取器：每次匹配成功都在堆上 new Some(Tuple2(fileId, offset))！
object PackedLsnSlow {
  def unapply(raw: Long): Option[(Int, Int)] =
    if (raw < 0L) None
    else Some(((raw >>> 32).toInt, (raw & 0xFFFFFFFFL).toInt))
}
```

在高频 WAL 位点路由循环里，每匹配一帧就分配一个 `Some` 和一个 `Tuple2`（外加两个 `Integer` 装箱对象！），4 次堆分配瞬间拉爆年轻代 GC。

实际上，Scala（特别是 **Scala 3 全面标准化** 之后）支持 **4 种底层 `unapply` 提取器协议**，按分配开销从低到高排列如下：

| 提取器协议 | 方法签名形态 | 适用场景 | 堆分配开销 |
| --- | --- | --- | --- |
| **1. 布尔测试（Boolean Match）** | `def unapply(x: T): Boolean` | 纯条件判定（如 `case Even()`、`case IsDdlFrame()`），不绑定变量 | **0 分配** |
| **2. Product 零条件直出（Product Match）** | `def unapply(x: T): P`（`P <: Product` 且提供 `_1`..`_N`） | **永不失败**的不可反驳解构（Scala 3 `case class` 默认生成此协议！） | **0 额外包装** |
| **3. Name-Based 零装箱协议（Scala 3 核武器）** | `def unapply(x: T): R`（`R` 只需有 `def isEmpty: Boolean` 与 `def get: Res`） | 可失败提取，配合 **`opaque type` / `AnyVal` / 原生值编码** 彻底绕开 `Option` 装箱 | **0 堆分配！** |
| **4. 传统 `Option` 与序列 `unapplySeq`** | `def unapply(x: T): Option[A]` / `def unapplySeq(x: T): Option[Seq[A]]` | 通用场景、变长序列匹配（正则捕获组、路径段切分） | 每次匹配分配 `Some` / `Tuple` |

来看 **Scala 3 Name-Based Pattern Matching + `opaque type`** 如何把高 32 位存 `fileId`、低 32 位存 `offset` 的 64 位压缩位点 `PackedLsn` 做成**100% 零堆分配（Zero-Allocation）**的模式匹配提取器：

```scala
// Scala 3：利用 Name-Based Pattern Matching 实现真正的零堆分配多字段提取！
object PackedLsn:
  // 内部使用 -1L 作为哨兵值表示“匹配失败（None）”，正常值直接就是原生 64-bit long！
  opaque type OptLsn = Long

  object OptLsn:
    inline def empty: OptLsn = -1L
    inline def of(raw: Long): OptLsn = raw

  extension (o: OptLsn)
    inline def isEmpty: Boolean = o < 0L
    // get 返回自身（同样是原生 long），并直接提供 _1 / _2 命名访问器！
    inline def get: OptLsn      = o
    inline def _1: Int          = (o >>> 32).toInt
    inline def _2: Int          = (o & 0xFFFFFFFFL).toInt

  def pack(fileId: Int, offset: Int): Long =
    (fileId.toLong << 32) | (offset.toLong & 0xFFFFFFFFL)

  // 提取器返回 OptLsn：编译到 JVM 字节码后就是返回原生 long，零对象分配！
  def unapply(raw: Long): OptLsn =
    if raw < 0L then OptLsn.empty else OptLsn.of(raw)

// 调用侧：完全像普通 case class 一样优雅解构，但热路径 0 GC 分配！
def formatBinlogPos(rawLsn: Long): String = rawLsn match
  case PackedLsn(fileId, offset) => s"mysql-bin.$fileId:$offset"
  case _                         => "INVALID_LSN"
```

把上面 `formatBinlogPos` 反编译为字节码后，既没有 `Some`，没有 `Tuple2`，也没有 `Integer.valueOf`——整个匹配过程退化为一条原生 `lcmp`（判断 `< 0L`）外加一条无符号右移 `lushr` 和按位与 `land` 指令！这就是为什么 Scala 3 能在保持极高抽象表达力的同时，写出媲美 C/Rust 零拷贝解析性能的核心秘密。

### 3.3 穷尽性检查（Exhaustivity Check）与 Space Analysis 算法为何会“失灵”？

Scala 3（Dotty）的穷尽性检查底层采用 **Space Analysis（空间覆盖分析）算法**：编译器把被匹配表达式的静态类型看作一个全集空间 $S$，把每一个 `case P_i` 模式看作子空间 $P_i$，顺序执行空间求差运算：
$$R = (((S \setminus P_1) \setminus P_2) \dots \setminus P_k)$$
当所有分支处理完毕后，若剩余空间 $R \neq \emptyset$，编译器就能直接把 $R$ 具象化为**缺失的反例样例**（例如 `match may not be exhaustive. It would fail on pattern case: TableState.Paused(_, _, _)`）报给开发者。

但在以下 **3 种边界场景** 下，Space Analysis 会出现看似“失灵”或误报的现象，工程中必须精准拿捏：

1. **JVM 泛型擦除导致的静默匹配错误（Unchecked Type Test）**：
   ```scala
   def inspectBatch(x: Any): String = x match
     case xs: List[Int]    => s"int-list(${xs.headOption})"
     case ys: List[String] => s"str-list(${ys.headOption})" // 永远不可达！
     case _                => "other"
   ```
   由于 JVM 在运行期把 `List[Int]` 和 `List[String]` 全部擦除为裸 `List`，第一条分支实际执行的是 `x.isInstanceOf[List[_]]`！传入 `List("hello")` 时会错误命中第一条分支，紧接着把 `"hello"` 当成 `Int` 拆箱时抛出 `ClassCastException`！
   - **解法**：编译期务必开启 `-Wunchecked` / `-Xfatal-warnings`；若确实需要对泛型集合做运行时类型分派，要么用外层 ADT 显式包装（`enum Batch { case Ints(xs: List[Int]); case Strs(xs: List[String]) }`，最推荐），要么在数组/自定义容器上结合 `scala.reflect.ClassTag[T]` 保留元素运行时 `Class[_]` 信息。
2. **带守卫条件（Guard `if cond`）的分支**：
   ```scala
   def sign(x: Boolean): Int = x match
     case b if b  => 1
     case b if !b => -1
   // 编译器依然告警：match may not be exhaustive!
   ```
   因为 Guard 里可以写任意图灵完备的布尔表达式，静态分析无法在一般情况下判定 `cond1 || cond2` 恒真，所以 Space Analysis 保守地认为**任何带 `if` 守卫的分支从全集空间减去的覆盖面积都是空集 $\emptyset$**。因此只要用了 Guard，同一分支形态下必须保留不带 Guard 的兜底 `case`。
3. **非 `sealed` 开放类层级与 `@unchecked` 的精确边界**：
   `sealed` 的封闭性只在同一源文件（或 `enum` 定义内）生效。对于开放 `trait` 或已知由外部不变量保证子集的匹配（例如调用前已确认列表非空），只有当你能 100% 证明运行时不可能触发 `MatchError` 时，才可以在目标表达式上精确标注 `(xs: @unchecked) match { case head :: tail => ... }`，切忌为了消告警而在 `sealed` 状态机上滥用 `@unchecked`。

---

## 4 Union Type (`A | B`) 与 Intersection Type (`A & B`)

Scala 2 的类型系统缺少原生并集类型（Union Type），而它的交集近似品 `A with B` 又存在非交换律语义瑕疵。Scala 3 基于 DOT 演算正式引入了一等公民的 **Intersection Type (`A & B`)** 与 **Union Type (`A | B`)**，让类型代数真正补齐了逻辑“与”和“或”的对称性。

### 4.1 Intersection Type `A & B` vs Scala 2 `A with B`

在 Scala 2 中，同时要求一个参数具备“可重置位点”与“可上报指标”两种能力时，需要写 `Resettable with MetricEmitter`。然而 `with` 源于面向对象混入（Mixin），它**严格依赖书写顺序（非交换律）**：如果 `Resettable` 和 `MetricEmitter` 恰好都定义了同名方法 `def state: X`（返回类型不同但存在交集），`A with B` 会让右边的 `B` 线性化覆写左边的 `A`，导致 `A with B` 与 `B with A` 在类型系统里并不等价！

Scala 3 的 **`A & B`** 是纯粹的集合论交集类型：
- **严格交换律**：`A & B =:= B & A` 永远成立；
- **成员类型取交集**：若 `trait A { def children: List[Node] }` 且 `trait B { def children: List[WeightedNode] }`，那么 `(x: A & B).children` 的类型自动求交集为 `List[Node] & List[WeightedNode]`（由于 `List` 协变，直接化简为 `List[Node & WeightedNode]`），与 `A`、`B` 的书写先后毫无关系。

```scala
// Scala 3：用交集类型 A & B 组合正交能力约束（与顺序无关）
trait Checkpointable:
  def commitLsn(lsn: Long): Unit

trait Backpressurable:
  def pendingBytes: Long

def flushIfNeeded(target: Checkpointable & Backpressurable, lsn: Long, limit: Long): Boolean =
  if target.pendingBytes >= limit then
    target.commitLsn(lsn)
    true
  else false
```

### 4.2 Union Type `A | B`：无装箱的临时和类型与三大避坑守则

在 Scala 2 中，如果一个解析函数可能返回 `WalFrame`、`Heartbeat` 或 `ProtocolError` 三种已有独立类型，要么强行套一层嵌套 `Either[ProtocolError, Either[Heartbeat, WalFrame]]`（丑陋且每次返回分配 1~2 个 `Left`/`Right` 堆对象），要么专门定义一个新 `sealed trait` 包装类（同样多一层堆包装盒）。

Scala 3 的 **Union Type (`A | B`)** 允许直接把任意已有类型拼成并集，**运行时完全不分配任何包装盒对象**，值就是 `A` 或 `B` 本身：

```scala
final case class WalFrame(lsn: Long, payload: Array[Byte])
final case class Heartbeat(serverTsMs: Long)
final case class ProtocolError(code: Int, detail: String)

// 零包装盒联合返回类型：既满足交换律 (A | B =:= B | A)，也满足结合律 ((A | B) | C =:= A | B | C)
type DecodeOutcome = WalFrame | Heartbeat | ProtocolError

def handleOutcome(out: DecodeOutcome): String = out match
  case f: WalFrame      => s"APPLY lsn=${f.lsn}"
  case h: Heartbeat     => s"PING ts=${h.serverTsMs}"
  case e: ProtocolError => s"ERR(${e.code}): ${e.detail}"
```

不过 Union Type 绝不是万能银弹，工程落地必须牢记 **三大陷阱**：

1. **类型推导中的 LUB 宽化（Widening）规则**：
   如果你不显式写返回类型标注，直接写：
   ```scala
   val outcome = if isPing then Heartbeat(100L) else ProtocolError(500, "crc")
   ```
   Scala 3 编译器**不会**自动把 `outcome` 推导为 `Heartbeat | ProtocolError`，而是会主动将其**宽化（Widen）**为它们的最小公共父类型 `Object` / `Product`（或 `Matchable`）！这是编译器刻意为之的防污染设计——否则普通 `if-else` 分支稍有不同就会让复杂 Union 类型像病毒一样蔓延到整个代码库。**规则：需要 Union Type 时，务必显式标注类型（如 `val outcome: Heartbeat | ProtocolError = ...`）或在方法返回签名处声明。**
2. **JVM 类型擦除导致无法区分同擦除分支**：
   `List[Int] | List[String]` 在编译期合法，但在 JVM 字节码里两者都被擦除为 `List`，因此你在 `match` 中无法安全区分 `case _: List[Int]` 与 `case _: List[String]`！涉及泛型容器联合时，依然应该使用带独立外层标签的 `enum` 或 `Either`。
3. **搭配 `-language:strictEquality` 与 `CanEqual` 堵死“跨类型相等”漏洞**：
   JVM 与 Scala 2 长期存在一个臭名昭著的隐形 Bug：`def ==(that: Any): Boolean` 允许任意两个风马牛不相及的类型做相等判断——比如把 `val id: TableId` 与 `"1001"` 比较（`id == "1001"`）在 Scala 2 中合法编译，运行期静默返回 `false`！
   在 Scala 3 中开启 `import scala.language.strictEquality`（或编译参数 `-language:strictEquality`）后，编译器要求所有 `a == b` 必须存在合法的 **`CanEqual[A, B]`** 类型类证据。对于自定义 ADT / `enum` / `case class`，只需添加 **`derives CanEqual`**，就能在编译期彻底消灭 `TableId == String` 或 `Option[Long] == Long` 这类致命笔误！

---

## 5 零开销新类型：`AnyVal`（Scala 2）vs `opaque type`（Scala 3）深度对比

### 5.1 原始类型痴迷（Primitive Obsession）的真实代价

在分布式存储与流同步代码里，一个函数签名经常同时接收好几个 `Long` 或 `String`：

```scala
// 灾难隐患：三个参数全是 Long，调用方把 tableId 和 lsn 写反，编译器毫无察觉！
def recordCheckpoint(tableId: Long, epoch: Long, lsn: Long): Unit = ???
```

为了防传错参，工程上迫切需要 **Newtype（新类型）**：在编译期把 `TableId`、`Epoch`、`Lsn` 严格区分成互不兼容的独立类型，同时在运行期希望它们依然是**原生 64 位 `long`**，不产生任何额外堆对象与 GC 压力。

### 5.2 Scala 2 `extends AnyVal` 的字节码真相与四大强制装箱退化

Scala 2.10 引入的值类（Value Class：`class TableId(val value: Long) extends AnyVal`）原本就是为了解决 Newtype 开销问题。在最简单的直接传参场景下：

```scala
// Scala 2.13 Value Class
final class TableId(val value: Long) extends AnyVal
def route(id: TableId): Int = (id.value % 16L).toInt
```

反编译 `route` 的 JVM 字节码，确实被擦除成了 `public int route(long)`，没有创建 `TableId` 对象。

**然而 `AnyVal` 是一张千疮百孔的“脆纸”！** 一旦出现以下 **4 种日常高频场景** 中的任意一种，JVM 字节码会立刻默默退化为 `new TableId(long)` **强制堆装箱（Boxing）**，性能瞬间雪崩：

1. **进入任何泛型类型参数位置**：`Option[TableId]`、`List[TableId]`、`Map[TableId, TableState]`、`Future[TableId]`、`Either[Err, TableId]`——由于 `TableId` 不是 JVM 原生基本类型，泛型槽位必须存对象引用，于是编译器生成海量 `new TableId(id)` 装箱实例！更讽刺的是，把 `Long` 放进 `Option[Long]` 最多装箱 1 层（`java.lang.Long`），而 `Option[TableId]` 不仅分配了 `TableId` 对象，还把原本可由 `Long.valueOf` 缓存的值强行变成无缓存堆分配；
2. **存入数组 `Array[TableId]`**：`Array[Long]` 在 JVM 里是紧凑连续的原生 `long[]`（每元素 8 字节，极佳 CPU Cache 预取）；而 `Array[TableId]` 在字节码里竟然编译成了对象指针数组 **`[LTableId;`（`TableId[]`）**！100 万个 `TableId` 会立刻在堆上分配 100 万个独立的 `TableId` 对象头（每个 24 字节起）+ 引用数组，内存暴涨 **3.5 倍以上**且充满指针追踪（Pointer Chasing）；
3. **作为类型测试或模式匹配目标**：只要写出 `case id: TableId => ...`，触发 `instanceof`，立刻强制装箱；
4. **向上转型为任何 `trait`（包括 `Any`、`Ordered[TableId]`、`Comparable`）**：哪怕只为 `TableId` 混入一个通用标记特质 `trait EntityId extends Any`，一旦以 `EntityId` 传参就彻底退化为堆对象。

### 5.3 Scala 3 `opaque type`：真正 100% 零堆分配的领域类型体系

Scala 3 的 **`opaque type`（不透明类型别名）** 从根本上换了设计范式：**根本不生成包装类**，而是利用编译器的作用域可见性规则，在定义它的作用域内部将其视为底层真实类型（如 `Long`），而在作用域外部彻底隐藏它的底层实现！

来看一套可直接用于生产分布式引擎的零开销领域类型建模模板：

```scala
// Scala 3：100% 零堆分配的强类型领域 ID 与位点体系
package cn.xuyinyin.magic.cdc.types

object DomainTypes:
  opaque type TableId = Long
  opaque type Epoch   = Long
  opaque type Lsn     = Long

  object TableId:
    inline def apply(raw: Long): TableId = raw
    def parse(s: String): Either[String, TableId] =
      s.toLongOption.filter(_ > 0L).toRight(s"Invalid TableId: $s")

    extension (id: TableId)
      inline def raw: Long = id
      inline def shard(shardCount: Int): Int = math.floorMod(id, shardCount)

    given Ordering[TableId] = Ordering.Long
    given CanEqual[TableId, TableId] = CanEqual.derived

  object Epoch:
    inline def apply(raw: Long): Epoch = raw
    extension (e: Epoch)
      inline def raw: Long  = e
      inline def next: Epoch = e + 1L

  object Lsn:
    inline def apply(raw: Long): Lsn = raw
    extension (lsn: Lsn)
      inline def raw: Long = lsn
      inline def >(other: Lsn): Boolean  = lsn > other
      inline def >=(other: Lsn): Boolean = lsn >= other
      inline def distanceTo(target: Lsn): Long = target - lsn

    given Ordering[Lsn] = Ordering.Long
```

再看作用域外部的使用体验与编译期防呆效果：

```scala
import cn.xuyinyin.magic.cdc.types.DomainTypes.*

def recordCheckpoint(tableId: TableId, epoch: Epoch, lsn: Lsn): Unit =
  val shard = tableId.shard(64)
  println(s"shard=$shard table=${tableId.raw} epoch=${epoch.raw} lsn=${lsn.raw}")

val tid   = TableId(1001L)
val epoch = Epoch(7L)
val lsn   = Lsn(98234120L)

recordCheckpoint(tid, epoch, lsn)    // ✅ 编译通过
// recordCheckpoint(lsn, epoch, tid) // ❌ 编译直接报错：Found Lsn, Required TableId！
// val bad: Long = tid + 1L          // ❌ 编译直接报错：外部看不到 TableId 是 Long！

// 终极优势：Array[TableId] 在 JVM 字节码里直接就是原生连续内存 long[]！
val batchIds: Array[TableId] = Array(TableId(1L), TableId(2L), TableId(3L))
```

*(进阶技巧：如果你希望外部允许某种只读子类型边界，还可以给 `opaque type` 加上界约束，例如 `opaque type NonEmptyTableName <: String = String`——外部可以把 `NonEmptyTableName` 直接当 `String` 传给日志或 JDBC API，但绝不能把未经校验的裸 `String` 赋给 `NonEmptyTableName`！)*

下面这张 JVM 内存与字节码实测对照表，直观揭示了 `AnyVal` 与 `opaque type` 的天壤之别：

| 使用场景 | Scala 2 `extends AnyVal`（JVM 字节码） | Scala 3 `opaque type Id = Long`（JVM 字节码） |
| --- | --- | --- |
| **直接方法参数 `def f(id: Id)`** | `f(long)`（无装箱） | `f(long)`（无装箱，配合 `inline` 甚至无桥接方法） |
| **`case class` 字段 `val id: Id`** | `private final long id` | `private final long id` |
| **原生数组 `Array[Id]`** | ❌ **`Id[]` 对象数组 + N 个堆对象**（内存暴涨 3.5×+） | ✅ **原生 `long[]` 连续内存**（0 包装对象） |
| **泛型容器 `Option[Id]` / `List[Id]`** | ❌ 分配 `new Id(long)`（**无缓存堆对象**） | 与 `Option[Long]` 完全一致（走 JVM `java.lang.Long` 常规装箱，无额外 `Id` 类元数据与对象） |
| **配合 `extension` + `inline`** | 需要额外伴生单例静态转发方法调用 | **`inline` 直接在调用点展开为裸 `long` 指令**（连方法调用帧都消失） |
| **伴生类文件开销** | 生成 `Id.class` + `Id$.class` 两个真实字节码类 | **不生成任何 `Id` 运行时包装类**（信息仅存于 `.tasty`） |

---

## 6 函数式错误处理体系：从 `Option` / `Either` / `Try` 到 Scala 3 `boundary` / `break`

在分布式系统中，用 `throw new RuntimeException(...)` 传递常规业务失败有两大恶果：**其一，方法签名完全隐藏了失败契约（Java/Scala 不强制 checked exception）**；**其二，JVM 每次 `new Exception` 都要同步抓取完整线程栈帧（`fillInStackTrace`），在高并发解析失败流中能直接把 CPU 打满。**

### 6.1 `Option` / `Either` / `Try` 与 `NonFatal` 的精确边界

Scala 标准库提供了三个正交的显式容错容器，工程中必须严格按语义选用，不可混为一谈：

| 容器 | 精确语义边界 | 典型工程场景 | 常见反模式 |
| --- | --- | --- | --- |
| **`Option[A]`** | **值可能缺失**，且“缺失”是正常常态，无需解释原因 | `Map.get`、可选配置项、查找表缓存 | ❌ 用 `None` 掩盖 IO 超时或协议校验失败，导致上层无法排查根因 |
| **`Either[E, A]`** | **领域预期内的强类型失败 `E`** 或成功值 `A`（Scala 2.12+ 默认右偏，支持 `map`/`flatMap`/`for` 短路） | 协议解码错误、状态机非法迁移、配额超限（`E` 应建模为封闭 `enum` ADT！） | ❌ 用 `Either[String, A]` 满天飞，导致调用方只能靠字符串正则判断错误类别 |
| **`Try[A]`** | **隔离不可控的外部 Java/IO 异常**，将其转为不可变值 `Success`/`Failure` | 包装 JDBC 调用、文件读写、第三方未校验 SDK | ❌ 拿 `Try` 替代所有业务校验，或者把异常堆栈当业务错误码传来传去 |

**必须牢记的 `NonFatal` 生存法则**：
在 Scala 捕获异常时，**永远不要写 `case e: Throwable =>`**！JVM 中有一类致命错误（Fatal Errors）绝不允许被业务代码吞掉：
- `VirtualMachineError`（如 `OutOfMemoryError`、`StackOverflowError`）：JVM 已处于不一致或资源枯竭态，强行吞掉只会让进程进入僵尸假死；
- `ThreadDeath`、`LinkageError`、`InterruptedException`（吞掉中断信号会破坏线程池优雅停机）；
- **`scala.util.control.ControlThrowable`**（Scala 内部非局部跳转与 `boundary/break` 的底层载体，吞掉它会直接破坏控制流！）。

标准库的 `Try(...)` 内部和工程手写 `catch` 块都必须使用 **`scala.util.control.NonFatal`** 提取器：

```scala
import scala.util.control.NonFatal

def safeDecode(bytes: Array[Byte]): Either[DecodeError, WalFrame] =
  try parseRawFrame(bytes)
  catch
    case NonFatal(ex) => Left(DecodeError.CorruptedPayload(ex.getMessage))
    // OutOfMemoryError / InterruptedException / ControlThrowable 会自动穿透向上抛出！
```

### 6.2 Scala 3 `scala.util.boundary` / `break`：告别昂贵异常与非局部 `return`

当业务流水线包含循环遍历、嵌套条件与多步校验（例如校验一个包含 500 帧的 WAL 批次，只要任意一帧校验失败就立刻短路返回错误 `Left(err)`），传统函数式风格往往面临两难：
- 用嵌套 `Either` 的 `foldLeft` 或 `for`-comprehension，代码可读性下降，且每步都要创建闭包对象；
- 在 Scala 2 中若在 `.foreach { frame => if (bad) return Left(err) }` 里写**非局部 `return`（Non-Local Return）**，编译器底层会悄悄抛出 `NonLocalReturnControl` 异常来跨栈帧跳出——这不仅隐蔽、容易被外部 `catch Throwable` 误吞，而且**已在 Scala 3 中正式废弃（Deprecated）**！

**Scala 3.3+ 标准库推出的 `scala.util.boundary` 与 `boundary.break` 彻底终结了这个两难**：

```scala
import scala.util.boundary, boundary.break

enum BatchError:
  case EmptyBatch
  case NonMonotonicLsn(prev: Long, cur: Long)
  case OversizedFrame(lsn: Long, bytes: Int)

// 强类型直接风格（Direct-Style）早返回：零栈追踪异常，编译期校验 Label 类型！
def validateBatch(
  frames: Vector[WalFrame],
  maxFrameBytes: Int
): Either[BatchError, Long] = boundary:
  if frames.isEmpty then break(Left(BatchError.EmptyBatch))

  var prevLsn = -1L
  var totalBytes = 0L
  var i = 0
  while i < frames.length do
    val f = frames(i)
    if f.lsn <= prevLsn then
      break(Left(BatchError.NonMonotonicLsn(prevLsn, f.lsn)))
    if f.payload.length > maxFrameBytes then
      break(Left(BatchError.OversizedFrame(f.lsn, f.payload.length)))
    prevLsn = f.lsn
    totalBytes += f.payload.length
    i += 1

  Right(totalBytes)
```

甚至可以结合上下文函数（`using Label[Either[E, Nothing]]`）封装一个极度清爽的 `.?` 解包扩展方法，让多步 `Either` 编排拥有类似 Rust `?` 操作符的**直接风格（Direct-Style）**体验：

```scala
import scala.util.boundary, boundary.{Label, break}

object eitherBoundary:
  inline def apply[E, A](inline body: Label[Either[E, Nothing]] ?=> A): Either[E, A] =
    boundary[Either[E, A]]:
      Right(body)

  extension [E, A](ea: Either[E, A])
    inline def ?(using Label[Either[E, Nothing]]): A = ea match
      case Right(a) => a
      case Left(e)  => break(Left(e))

// 零嵌套、零中间闭包、强类型短路的 Direct-Style 编排：
def processFramePipeline(raw: Array[Byte]): Either[BatchError, Long] = eitherBoundary:
  val batch  = decodeBatch(raw).?       // 若为 Left，直接短路跳出 entire boundary！
  val bytes  = validateBatch(batch, 16 * 1024 * 1024).?
  bytes
```

**`boundary` / `break` 的底层性能真相**：
1. **单函数局部跳转零异常优化**：当 `break` 直接位于 `boundary` 同一方法体内（没有跨越嵌套闭包边界，如上面 `validateBatch` 里的 `while` 循环）时，Scala 3 编译器会在优化阶段直接将 `boundary`/`break` **重写为纯 JVM 字节码局部 `goto` 跳转**，连对象都不分配！
2. **跨闭包跳出零栈追踪**：即使 `break` 位于嵌套 lambda（如 `frames.foreach(f => if bad then break(...))`）内部，它抛出的内部 `scala.util.boundary.Break` 继承自 `ControlThrowable`（覆盖 `fillInStackTrace` 直接返回 `this`），**完全不抓取 JVM 线程栈轨迹**，比常规异常快 100 倍以上；同时每个 `boundary` 持有唯一的 `Label` 对象标识，保证多层嵌套 `boundary` 绝不会跳错边界！

---

## 7 生产工程避坑清单与小结

把 ADT、模式匹配内核与零开销新类型落到真实生产系统，记住以下六条硬核守则：

1. **禁止用宽表 `Option` 堆砌状态机**：一旦一个类里出现 3 个以上“仅在特定 `status` 下非空”的 `Option` 字段，立即重构为 `enum` / `sealed trait` 和类型 ADT，让编译器替你做状态完整性验证。
2. **Scala 2 的 `sealed trait` 记得加 `extends Product with Serializable`；Scala 3 一律首选 `enum`**：不要再在任何新代码里使用 `scala.Enumeration`。
3. **热路径自定义提取器切忌返回 `Option[TupleN]`**：在协议帧解码、日志位点路由等高频路径上，使用 Scala 3 的 Name-Based Pattern Matching（`isEmpty`/`get`）或 `Product` 协议消除每次匹配的堆分配；对操作码整型分发加上 `@switch` 锁死 JVM `tableswitch`。
4. **永远把 `-Wunchecked` 与 `-Xfatal-warnings` 放进 CI**：堵死 JVM 泛型擦除在 `match` 中的静默误匹配与 `sealed`/`enum` 漏分支隐患；不要轻易使用 `@unchecked`。
5. **警惕 Scala 2 `AnyVal` 进数组与泛型的装箱雪崩，Scala 3 全面迁移到 `opaque type`**：`Array[AnyValType]` 实际上是对象指针数组，而 `Array[OpaqueLong]` 是真正的连续原生 `long[]`。
6. **所有 `catch` 一律用 `case NonFatal(ex)`，Scala 3 早返回全面切向 `boundary` / `break`**：绝不吞掉 `OutOfMemoryError`、`InterruptedException` 与 `ControlThrowable`，同时用 `derives CanEqual` + `-language:strictEquality` 彻底杜绝跨类型 `==` 静默返回 `false` 的幽灵 Bug。

数据建模与错误处理立稳之后，下一篇我们深入 Scala 的另一半核心战斗力——**高阶函数 `invokedynamic` 字节码、`@tailrec` 与 Trampoline 蹦床、`for` 推导脱糖引擎、Scala 2.13/3 现代集合库（Radix-Balanced `Vector` 与 CHAMP `HashMap`）底层数据结构，以及 Scala 3 多态函数与上下文函数**——见[第三篇：函数式编程与现代集合库](03-functional-programming-and-collections.md)。
