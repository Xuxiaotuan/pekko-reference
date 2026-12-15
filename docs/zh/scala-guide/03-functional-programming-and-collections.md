# Scala 深度精讲（三）：函数式编程与现代集合库——高阶函数、尾递归、`for` 推导与集合性能

作者：xuyinyin
[总目录](README.md) · [01. 哲学与语法演进](01-scala-philosophy-and-syntax-evolution.md) · [02. ADT 与模式匹配](02-adt-pattern-matching-and-error-handling.md) · [03. 函数式与集合](03-functional-programming-and-collections.md) · [04. 类型系统深潜](04-type-system-variance-and-polymorphism.md) · [05. implicit 到 given/using](05-implicits-to-given-using-extension.md) · [06. 并发、宏与迁移](06-concurrency-macros-and-migration-guide.md)

学 Scala 函数式编程，真正要吃透的不是“背下 `map / filter / foldLeft`”，而是理解三件影响代码质量与性能的底层事实：
1. **函数值、柯里化、By-Name 参数与 `@tailrec` 在 JVM 字节码里究竟怎么跑？**
2. **看似神奇的 `for-comprehension` 脱糖后到底是什么？为什么它能统一操作 `Option`、`Either`、`List` 和 `Future`？**
3. **Scala 2.13 重写后的集合库（Scala 3 直接沿用！）里，`List / Vector / LazyList / View` 各自的时间复杂度与内存陷阱在哪？**

同时，本篇也会重点点出 **Scala 3 在自动 Eta-expansion、多态函数类型与上下文函数（Context Functions）** 上的关键进化。

---

## 1 高阶函数、柯里化与 By-Name 参数

### 1.1 柯里化（Currying）与自定义控制抽象
多参数列表不仅是为了“偏应用”，在 Scala 中它有三大实用威力：**支持更好类型推导（前一组参数推导出的类型可供后一组使用）**、**尾部参数可传 `using` / `implicit` 上下文**、以及**配合 By-Name 参数（`=> A`）造出像原生语法一样的控制结构**！

```scala
// 自定义带耗时统计与资源释放的 DSL（By-Name 参数 `block: => A` 延迟到函数体内才求值！）
def timed[A](label: String)(block: => A): A = {
  val t0  = System.nanoTime()
  val res = block
  println(s"[$label] took ${(System.nanoTime() - t0) / 1e6} ms")
  res
}

// 调用起来宛如语言内置关键字：
val rows = timed("load-catalog") {
  fetchTablesFromDb()
}
```

### 1.2 `@tailrec`：把函数式递归编译为零栈开销的 `while` 循环
函数式风格提倡用递归替代可变 `var` 循环，但普通递归深度超过几千层就会抛出 `StackOverflowError`。只要递归调用位于函数的**绝对最后一步（尾位置）**，加上 `@scala.annotation.tailrec`，编译器就会在字节码层面把它**彻底重写成 JVM `goto / while` 循环（恒定 $O(1)$ 栈帧）**；若你不小心写成了非尾递归，编译器会直接报错提醒！

```scala
import scala.annotation.tailrec

def sumRange(n: Long): Long = {
  @tailrec
  def loop(cur: Long, acc: Long): Long =
    if (cur <= 0L) acc
    else loop(cur - 1L, acc + cur) // 尾调用：无任何外层未决运算
  loop(n, 0L)
}
```

---

## 2 `for` 推导的脱糖真相：根本不是循环，而是 Monad 语法糖！

很多 Java 程序员以为 Scala 的 `for (...) yield ...` 只是增强 `for` 循环。其实编译器在编译期会把它机械地**脱糖（Desugar）成嵌套的 `flatMap`、`map` 与 `withFilter` 调用**：

```scala
// 优雅的 for-comprehension（支持 Option / Either / Try / Future / List 等一切实现 flatMap/map 的类型）
val totalPrice: Either[String, BigDecimal] =
  for {
    user   <- findUser(userId)          // Either[String, User]
    cart   <- loadCart(user.id)         // Either[String, Cart]
    if cart.items.nonEmpty              // withFilter
    coupon <- resolveCoupon(cart.code)  // Either[String, BigDecimal]
  } yield cart.rawTotal - coupon

// 编译器脱糖后的等价代码：
findUser(userId).flatMap { user =>
  loadCart(user.id).withFilter(_.items.nonEmpty).flatMap { cart =>
    resolveCoupon(cart.code).map { coupon =>
      cart.rawTotal - coupon
    }
  }
}
```
> **关键洞察**：一旦中间任何一步返回 `Left("user not found")` 或 `None`，后面的 `flatMap` 全部自动短路跳过，直接把错误原样透出——这就是为什么函数式 Scala 几乎不需要满屏 `if (x == null) return ...`！

---

## 3 Scala 2.13 / 3 现代不可变集合库：选型与性能防坑

Scala 2.13 对整个集合库做了彻底重写（消除了臭名昭著的 `CanBuildFrom` 隐式地狱），**Scala 3 100% 复用 Scala 2.13 的标准集合库**。选错集合往往是生产性能下降 10 倍的元凶，记住这张复杂度表：

| 不可变集合 | 头部追加 (`+:`) | 尾部追加 (`:+`) | 随机索引 (`apply(i)`) | 底层数据结构与适用场景 |
| --- | :---: | :---: | :---: | --- |
| **`List[A]`** | **$O(1)$** | $O(n)$ ❌ | $O(n)$ ❌ | 单向持久链表；适合头部构造、模式匹配 `head :: tail` 与尾递归。**严禁在循环里对 `List` 尾部 `:+`！** |
| **`Vector[A]`** | **$eC$** | **$eC$** | **$eC$** | **32 叉宽基数树（树高 ≤ 6，事实常数时间）**；日常通用不可变序列**默认首选**（本仓 `pekko-reference` 全仓主力序列！） |
| **`ArraySeq[A]`** | $O(n)$ | $O(n)$ | **$O(1)$** | 不可变数组封装；适合一次构建、高频随机按索引读取的只读大数组 |
| **`LazyList[A]`** | $O(1)$ | 惰性 | $O(n)$ | 取代 Scala 2.12 已废弃的 `Stream`（修复了 `Stream` 头部强求值坑），完全惰性求值，适合无限序列 |
| **`Map` / `Set`** | 查/改 **$eC$** | — | — | 底层为 **CHAMP（压缩哈希数组映射前缀树）**，内存紧凑且结构共享（Structural Sharing） |

### 链式操作的性能陷阱：用 `.view` 或 `.iterator` 消灭中间集合分配
如果对一个 100 万元素的 `Vector` 写 `vec.map(f).filter(p).map(g).take(10)`：
- **直接链式调用**：会先分配 100 万元素临时 `Vector` → 再分配几十万过滤 `Vector` → 再分配新 `Vector` → 最后只取前 10 个！
- **加上 `.view`（惰性视图）**：`vec.view.map(f).filter(p).map(g).take(10).toVector` 彻底融合为单次遍历，**0 中间集合分配，算够 10 个元素当场停止**！

---

## 4 Scala 2.13 vs Scala 3 函数特性核心差异

| 函数特性 | Scala 2.13 | Scala 3（3.x） |
| --- | --- | --- |
| **方法转函数（Eta-expansion）** | 常需手写占位下划线 `val f = myMethod _` | **全自动 Eta-expansion**：直接写 `val f = myMethod`，告别恼人的 `_` |
| **可变参数展开** | `sum(xs: _*)` | 新增更直观的 **`sum(xs*)`**（仍兼容 `: _*`） |
| **多态函数类型** | ❌ 不支持（只能写带泛型参数的 `def`，不能把泛型函数当一等值传递） | ✅ **原生支持**：`val id: [A] => A => A = [A] => (x: A) => x` |
| **上下文函数（Context Functions）** | ❌ 不支持（写 DSL 需手动在每个 lambda 里接 `implicit ctx =>`） | ✅ **原生支持 `Ctx ?=> R`**：编译器自动向嵌套 lambda 注入上下文，是构建类型安全 DSL 与 Direct-Style 并发的核武器！ |

```scala
// Scala 3 上下文函数（Context Function）示例：DSL 内部零样板自动传参！
type Executable[T] = ExecutionContext ?=> Future[T]

def runAsync(name: String): Executable[Int] =
  // 无需显式声明 (implicit ec: ExecutionContext)，summon[ExecutionContext] 自动在作用域内！
  Future(name.length)
```

---

## 小结

写出既优雅又快如闪电的 Scala 函数式代码，记住四条实战守则：
1. 默认用 **`Vector`** 替代 `List`（除非明确只做头部构造/拆解），多步链式变换加 **`.view`** 消灭中间对象；
2. 深度递归一律加 **`@tailrec`** 让编译器保证 $O(1)$ 栈帧；
3. 用 **`for-comprehension`** 组合 `Option / Either / Try`，告别嵌套 `if-else`；
4. 切到 Scala 3 后，善用 **自动 Eta-expansion** 与 **Context Functions (`?=>`)** 写出极度清爽的领域 DSL。

下一篇我们直击 Scala 最强大也最具挑战性的硬核领地——**类型系统与多态（协变/逆变、路径依赖、Scala 3 Type Lambda、Match Types 与 Trait 参数）**——见[第四篇：Scala 类型系统深潜](04-type-system-variance-and-polymorphism.md)。
