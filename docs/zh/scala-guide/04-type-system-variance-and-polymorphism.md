# Scala 深度精讲（四）：Scala 类型系统深潜——型变、边界、路径依赖、Type Lambda 与 Match Types

作者：xuyinyin
[总目录](README.md) · [01. 哲学与语法演进](01-scala-philosophy-and-syntax-evolution.md) · [02. ADT 与模式匹配](02-adt-pattern-matching-and-error-handling.md) · [03. 函数式与集合](03-functional-programming-and-collections.md) · [04. 类型系统深潜](04-type-system-variance-and-polymorphism.md) · [05. implicit 到 given/using](05-implicits-to-given-using-extension.md) · [06. 并发、宏与迁移](06-concurrency-macros-and-migration-guide.md)

很多人说 Scala 的学习曲线陡峭，80% 指的就是它的**类型系统**——但恰恰也是这套类型系统，让 Apache Pekko Typed 能在编译期锁死异步消息类型、让 Spark/ZIO/Cats 能在编译期证明副作用与并发约束。

这一篇用最直白的工程直觉拆解 **型变（`+A / -A`）、上下界、路径依赖类型**，并重点展示 **Scala 3 扫清 Scala 2 历史怪胎的四大类型升级：原生 Type Lambda、Trait 参数、Match Types 与 `open` 类修饰符**。

---

## 1 协变（`+A`）、逆变（`-A`）与不变：一条口诀彻底记住

假设 `Dog <: Animal`（`Dog` 是 `Animal` 的子类型）。那么容器 `Box[Dog]` 和 `Box[Animal]` 是什么关系？

| 声明方式 | 名称 | 子类型关系 | 一句话直觉与典型代表 |
| --- | --- | --- | --- |
| `Box[A]` | **不变（Invariant）** | 毫无关系 | **既能读又能写**的可变容器（如 `Array[A]`、`mutable.ArrayBuffer[A]`）——如果允许把 `Array[Dog]` 当 `Array[Animal]` 传进去，别人往里塞一只 `Cat` 运行时就炸了！ |
| `Box[+A]` | **协变（Covariant）** | `Box[Dog] <: Box[Animal]` | **只出不进（生产者 / 不可变容器）**：`List[+A]`、`Vector[+A]`、`Option[+A]`、`Future[+T]` |
| `Box[-A]` | **逆变（Contravariant）** | `Box[Animal] <: Box[Dog]` | **只进不出（消费者 / 输入位置）**：能处理所有 `Animal` 的 `ActorRef[-T]`、`Encoder[-A]`，当然也能安全处理 `Dog`！ |

**终极例证：`Function1[-A, +B]` 与 Pekko `ActorRef[-T]`**：
- 为什么 Pekko Typed 的 **`ActorRef[-T]` 是逆变的**？假设一个日志 Actor 接受 `Any`（`ActorRef[Any]`），现在某个组件需要一个只发 `String` 的引用 `ActorRef[String]`——因为 `String <: Any`，所以 `ActorRef[Any] <: ActorRef[String]`，你可以直接把日志 Actor 传进去！
- 为什么不可变 `List[+A]` 的添加方法签名写成 `def ::[B >: A](elem: B): List[B]`？因为 `A` 是协变类型参数，不能直接出现在方法入参（逆变位置），用**下界 `[B >: A]`** 既守住了类型安全，又让 `cat :: listOfDogs` 自动拓宽返回 `List[Animal]`！

---

## 2 类型成员与路径依赖类型（Path-Dependent Types）

Scala 允许在类或 `trait` 里直接声明**抽象类型成员（`type Key`）**，并且不同对象实例上的内部类型是彼此严格隔离的（路径依赖类型）：

```scala
trait DatabaseSession {
  type TxHandle
  def begin(): TxHandle
  def commit(tx: TxHandle): Unit
}

def transfer(db1: DatabaseSession, db2: DatabaseSession): Unit = {
  val tx1: db1.TxHandle = db1.begin()
  db1.commit(tx1)   // ✅ 合法：tx1 属于 db1
  // db2.commit(tx1) // ❌ 编译直接报错！绝不可能把 MySQL 实例 1 的事务句柄误提交给实例 2！
}
```
这正是 Scala 3 底层 **DOT（Dependent Object Types）演算** 的核心思想——在编译期用零成本锁死跨实例资源隔离！

---

## 3 Scala 2.13 vs Scala 3 类型系统四大关键升级

### 3.1 告别丑陋的类型投影：原生 Type Lambda（`[X] =>> F[X]`）
在做高阶类型（Higher-Kinded Types，如 `Functor[F[_]]`）抽象时，常需要把二元类型 `Either[E, A]` 固定第一个参数 `E = String`，变成一元类型构造器。看看两代语法的天壤之别：

```scala
// ===== Scala 2.13：必须靠匿名结构类型投影（或额外装 kind-projector 编译器插件）=====
type StringEither[X] = Either[String, X]
// 匿名行内写法（臭名昭著的“Scala 2 天书”）：
trait MyFunctor[F[_]]
val f: MyFunctor[({ type L[X] = Either[String, X] })#L] = ???
```

```scala
// ===== Scala 3：原生一等公民 Type Lambda，零插件！=====
trait MyFunctor[F[_]]
val f: MyFunctor[[X] =>> Either[String, X]] = ???
```

### 3.2 告别 `early definitions` 怪胎：Scala 3 **Trait 参数（Trait Parameters）**
在 Scala 2 中，`trait` 不能带构造参数！如果子类在初始化顺序上依赖父 `trait` 的抽象 `val`，经常踩出 **`NullPointerException`**，被迫写成怪异的 `lazy val` 或 `new { val x = 1 } with MyTrait`（早期初始化语法，已在 Scala 3 彻底删除）。

Scala 3 允许 `trait` 直接像 `class` 一样声明构造参数，初始化顺序 100% 确定且清晰：

```scala
// ===== Scala 2.13：trait 不能有参数，必须靠抽象 val + lazy val 绕弯 =====
trait Greeting {
  def name: String
  lazy val msg: String = s"Hello, $name" // 若不用 lazy，子类覆写 val 时这里会读到 null！
}
```

```scala
// ===== Scala 3：原生 Trait 参数，彻底消除初始化顺序坑 =====
trait Greeting(val name: String):
  val msg: String = s"Hello, $name"

class Service extends Greeting("Pekko")
```

### 3.3 编译期类型级模式匹配：Scala 3 **Match Types**
Scala 3 允许直接对**类型本身做 `match` 模式匹配**，实现极强的编译期类型计算（在 Scala 2 中只能靠极其晦涩的隐式递归 `Aux` 模式如 Shapeless 模拟）：

```scala
// Scala 3：根据输入类型在编译期直接推导出精确的“元素类型”
type Elem[X] = X match
  case String      => Char
  case Array[t]    => t
  case Iterable[t] => t

val c: Elem[String]      = 'a'   // 编译期等价于 Char
val n: Elem[List[Int]]   = 42    // 编译期等价于 Int
```

### 3.4 显式继承控制：Scala 3 `open class` 与 `export` 组合转发
- **Scala 2**：普通 `class` 默认允许被外部文件随意 `extends` 继承（容易破坏脆弱基类），想禁止得手动写 `final`；
- **Scala 3**：引入 **`open class`** 关键字，明确区分“为继承而设计的扩展点”与“仅供组合使用的普通类”；同时新增 **`export delegate.*`** 语句，一行代码实现“组合优于继承”的方法转发，彻底告别手写几十个代理转发方法！

---

## 小结

| 类型特性 | Scala 2.13 | Scala 3（3.x） |
| --- | --- | --- |
| **高阶类型偏应用** | `({ type L[X] = Either[E, X] })#L`（或插件） | 原生 **`[X] =>> Either[E, X]`** |
| **Trait 构造参数** | ❌ 不支持（易踩初始化顺序 NPE） | ✅ **`trait Foo(x: Int)`** |
| **类型级计算** | 依赖 `implicit` 递归 + `Aux` 技巧 | 原生 **Match Types** |
| **组合委托转发** | 手写大量样板代理方法 | 一行 **`export inner.*`** |
| **继承契约** | 默认可继承 | 显式 **`open class`** 声明扩展意图 |

讲完类型系统本身，下一篇我们攻克 **Scala 2 到 Scala 3 改动最大、最受好评、也是面试和实战必考的核心模块**——从令人又爱又恨的 **`implicit` 魔法** 到清晰正交的 **`given / using / extension / derives`**——见[第五篇：上下文抽象大重构](05-implicits-to-given-using-extension.md)。
