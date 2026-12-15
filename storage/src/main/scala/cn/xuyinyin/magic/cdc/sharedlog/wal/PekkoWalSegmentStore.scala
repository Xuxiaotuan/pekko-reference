package cn.xuyinyin.magic.cdc.sharedlog.wal

import cn.xuyinyin.magic.cdc.spi.SharedLogFrame

import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.{Files, Path, StandardCopyOption, StandardOpenOption}
import scala.collection.mutable
import scala.util.control.NonFatal

/**
 * Local sequential rolling segment WAL engine powering C2 (`PekkoWalSharedLogBackend`, RFC-001 Track C2).
 *
 * On-disk layout under `dir`:
 * {{{
 *   seg_00000000000000000001.wal     # Append-only 64B-header + CRC32C + raw Deflate frames
 *   seg_00000000000000000001.idx     # Sparse global seq index (every 64 frames: seq -> fileOffset)
 *   seg_00000000000000000001.subidx  # 4 KB BloomFilter + per-subIdHash inverted offset table
 *   pinned_control.wal               # Rescued PROFILE/SCHEMA/BARRIER frames preserved across O(1) unlink
 * }}}
 *
 * Key properties:
 *   - Sequential `FileChannel` append with optional `force(false)` fsync (zero B+Tree / Undo / SQL overhead).
 *   - Crash-safe reopen: validates every frame CRC32C and truncates torn tail writes cleanly.
 *   - Raft Log Matching truncation: `truncateFrom(seq)` chops uncommitted split-brain tails via `FileChannel.truncate`.
 *   - $O(1)$ reclamation: rescues control frames into `pinned_control.wal`, then `Files.delete`s sealed segment triplets.
 */
final class PekkoWalSegmentStore(
    val dir: Path,
    val maxSegmentBytes: Long = 64L * 1024L * 1024L,
    val maxFramesPerSegment: Int = 100000,
    val syncOnAppend: Boolean = false)
    extends AutoCloseable {
  require(maxSegmentBytes >= 4096L, "maxSegmentBytes must be >= 4096")
  require(maxFramesPerSegment >= 8, "maxFramesPerSegment must be >= 8")

  import PekkoWalSegmentStore._

  Files.createDirectories(dir)

  private val segments         = mutable.ArrayBuffer.empty[SegmentMeta]
  private val pinnedFrames     = mutable.HashMap.empty[Long, SharedLogFrame]
  private val pinnedSourceKeys = mutable.HashMap.empty[String, (Long, String)]
  private var activeChannel: FileChannel = _
  private var activeSegment: SegmentMeta = _
  private var highestSeq: Long           = 0L
  private var highestEpoch: Long         = 0L
  private var committedSeq: Long         = 0L

  recoverFromDisk()

  def lastSeq: Long          = synchronized(highestSeq)
  def lastEpoch: Long        = synchronized(highestEpoch)
  def persistedCommitSeq: Long = synchronized(committedSeq)
  def segmentCount: Int      = synchronized(segments.size)
  def totalBytesOnDisk: Long = synchronized(segments.iterator.map(_.sizeBytes).sum)
  def pinnedCount: Int       = synchronized(pinnedFrames.size)
  def indexedKeyCount: Int   = synchronized(segments.iterator.map(_.sourceKeys.size).sum + pinnedSourceKeys.size)
  def epochAt(seq: Long): Option[Long] = synchronized {
    segments.find(s => seq >= s.baseSeq && seq <= s.maxSeq).flatMap(_.epochs.get(seq))
  }

  /**
   * Returns the highest retained `GROUP` frame sequence for `subscriptionId` up to `maxSeqInclusive`
   * (defaults to `Long.MaxValue`; pass `persistedCommitSeq` to enforce committed-only visibility).
   */
  def latestGroupSeqFor(subscriptionId: String, maxSeqInclusive: Long = Long.MaxValue): Long = synchronized {
    if (maxSeqInclusive >= highestSeq) {
      var best = 0L
      var i    = segments.size - 1
      while (i >= 0) {
        val s = segments(i).latestGroupBySub.getOrElse(subscriptionId, 0L)
        if (s > best) best = s
        i -= 1
      }
      best
    } else if (maxSeqInclusive <= 0L) {
      0L
    } else {
      val subHash = PekkoWalFrameCodec.hash64(subscriptionId)
      var best    = 0L
      var i       = segments.size - 1
      while (i >= 0 && best == 0L) {
        val seg = segments(i)
        if (seg.baseSeq <= maxSeqInclusive && seg.bloom.mightContain(subHash)) {
          seg.subOffsets.get(subHash).foreach { pairs =>
            val ch = openReadChannel(seg)
            try {
              var j = pairs.size - 1
              while (j >= 0 && best == 0L) {
                val (seq, offset) = pairs(j)
                if (seq <= maxSeqInclusive) {
                  val f = readFrameAt(ch, offset)
                  if (f.kind == "GROUP" && f.subscriptionId == subscriptionId) {
                    best = seq
                  }
                }
                j -= 1
              }
            } finally {
              if (ch ne activeChannel) ch.close()
            }
          }
        }
        i -= 1
      }
      best
    }
  }

  /** Snapshot of highest committed `GROUP` sequence per subscription (`seq <= persistedCommitSeq`). */
  def committedGroupSeqsBySub(): Map[String, Long] = synchronized {
    if (committedSeq <= 0L) Map.empty
    else if (committedSeq >= highestSeq) {
      val out = mutable.HashMap.empty[String, Long]
      segments.foreach { seg =>
        seg.latestGroupBySub.foreach { case (subId, seq) =>
          val prev = out.getOrElse(subId, 0L)
          if (seq > prev) out.put(subId, seq)
        }
      }
      out.toMap
    } else {
      val subs = mutable.HashSet.empty[String]
      segments.foreach { seg =>
        if (seg.baseSeq <= committedSeq) subs ++= seg.latestGroupBySub.keysIterator
      }
      subs.iterator.flatMap { subId =>
        val seq = latestGroupSeqFor(subId, committedSeq)
        if (seq > 0L) Some(subId -> seq) else None
      }.toMap
    }
  }

  /**
   * Durably advances the quorum-committed WAL watermark to `seq` (bounded by `highestSeq`) via atomic
   * replacement of `commit.meta`, so restarts never misclassify uncommitted local tail frames as committed.
   */
  def persistCommitSeq(seq: Long): Unit = synchronized {
    val bounded = math.min(seq, highestSeq)
    if (bounded > committedSeq) {
      committedSeq = bounded
      writeCommitMeta(committedSeq)
    }
  }

  /** Appends a contiguous batch of frames sequentially to disk and updates in-memory/segment indexes. */
  def appendBatch(frames: Vector[SharedLogFrame]): Vector[Array[Byte]] = synchronized {
    if (frames.isEmpty) Vector.empty
    else {
      val encodedOut = Vector.newBuilder[Array[Byte]]
      frames.foreach { f =>
        require(f.seq > highestSeq, s"non-monotonic WAL sequence: ${f.seq} <= $highestSeq")
        if (activeSegment == null || shouldRoll(activeSegment)) {
          rollSegment(f.seq)
        }
        val bytes  = PekkoWalFrameCodec.encodeFrame(f)
        val offset = activeSegment.sizeBytes
        writeFully(activeChannel, ByteBuffer.wrap(bytes))

        activeSegment.sizeBytes += bytes.length.toLong
        activeSegment.frameCount += 1
        activeSegment.maxSeq = f.seq
        activeSegment.seqOffsets.put(f.seq, offset)
        if ((activeSegment.frameCount - 1) % IndexStride == 0) {
          activeSegment.sparseIdx.append(f.seq -> offset)
        }
        if (f.subscriptionId.nonEmpty) {
          val subHash = PekkoWalFrameCodec.hash64(f.subscriptionId)
          activeSegment.bloom.add(subHash)
          activeSegment.subOffsets.getOrElseUpdate(subHash, mutable.ArrayBuffer.empty).append(f.seq -> offset)
          if (f.kind == "GROUP") {
            val prevMax = activeSegment.latestGroupBySub.getOrElse(f.subscriptionId, 0L)
            if (f.seq > prevMax) activeSegment.latestGroupBySub.put(f.subscriptionId, f.seq)
          }
        }
        if (f.sourceKey.nonEmpty) {
          activeSegment.sourceKeys.put(f.sourceKey, f.seq -> f.digest)
        }
        activeSegment.epochs.put(f.seq, f.epoch)
        highestSeq = f.seq
        if (f.epoch > highestEpoch) highestEpoch = f.epoch
        encodedOut += bytes
      }
      if (syncOnAppend && activeChannel != null) {
        activeChannel.force(false)
      }
      encodedOut.result()
    }
  }

  /**
   * Reads up to `limit` frames for `subscriptionId` with `afterSeq < seq <= maxSeqInclusive`, skipping
   * unrelated segments in $O(1)$ RAM via their 4 KB Bloom Filter and `pread`ing exact `.subidx` offsets.
   */
  def fetchSubscriptionFrames(
      subscriptionId: String,
      afterSeq: Long,
      limit: Int,
      maxSeqInclusive: Long = Long.MaxValue): Vector[SharedLogFrame] =
    synchronized {
      require(limit > 0, "limit must be positive")
      if (afterSeq >= maxSeqInclusive) return Vector.empty
      val subHash = PekkoWalFrameCodec.hash64(subscriptionId)
      val out     = Vector.newBuilder[SharedLogFrame]
      var count   = 0

      val segIt = segments.iterator
      while (segIt.hasNext && count < limit) {
        val seg = segIt.next()
        if (seg.baseSeq <= maxSeqInclusive && seg.maxSeq > afterSeq && seg.bloom.mightContain(subHash)) {
          seg.subOffsets.get(subHash).foreach { pairs =>
            val ch = openReadChannel(seg)
            try {
              var i = 0
              val n = pairs.size
              while (i < n && count < limit) {
                val (seq, offset) = pairs(i)
                if (seq > afterSeq && seq <= maxSeqInclusive) {
                  val f = readFrameAt(ch, offset)
                  if (f.subscriptionId == subscriptionId) {
                    out += f
                    count += 1
                  }
                }
                i += 1
              }
            } finally {
              if (ch ne activeChannel) ch.close()
            }
          }
        }
      }
      out.result()
    }

  /** Looks up a single frame by global sequence across active/sealed segments and `pinned_control.wal`. */
  def lookupFrame(seq: Long): Option[SharedLogFrame] = synchronized {
    segments
      .find(s => seq >= s.baseSeq && seq <= s.maxSeq)
      .flatMap { seg =>
        seg.seqOffsets.get(seq).map { offset =>
          val ch = openReadChannel(seg)
          try readFrameAt(ch, offset)
          finally if (ch ne activeChannel) ch.close()
        }
      }
      .orElse(pinnedFrames.get(seq))
  }

  def lookupBySourceKey(sourceKey: String): Option[(Long, String)] = synchronized {
    var i = segments.size - 1
    while (i >= 0) {
      val hit = segments(i).sourceKeys.get(sourceKey)
      if (hit.isDefined) return hit
      i -= 1
    }
    pinnedSourceKeys.get(sourceKey)
  }

  /**
   * Returns the highest `GROUP` sequence for `subscriptionId` at or below `cutSeq` in $O(1)$ per
   * segment using the 4 KB BloomFilter + `.subOffsets` (used by WAL-aware `verificationCut`).
   */
  def maxGroupSeqAtOrBefore(subscriptionId: String, cutSeq: Long): Long = synchronized {
    val subHash = PekkoWalFrameCodec.hash64(subscriptionId)
    var found   = 0L
    var i       = segments.size - 1
    while (i >= 0 && found == 0L) {
      val seg = segments(i)
      if (seg.baseSeq <= cutSeq && seg.bloom.mightContain(subHash)) {
        seg.subOffsets.get(subHash).foreach { pairs =>
          var j = pairs.size - 1
          while (j >= 0 && found == 0L) {
            val (seq, offset) = pairs(j)
            if (seq <= cutSeq) {
              val ch = openReadChannel(seg)
              try {
                val f = readFrameAt(ch, offset)
                if (f.subscriptionId == subscriptionId && f.kind == "GROUP") {
                  found = seq
                }
              } finally if (ch ne activeChannel) ch.close()
            }
            j -= 1
          }
        }
      }
      i -= 1
    }
    found
  }

  /** Reads raw contiguous frames strictly after `afterSeq` (used by `StreamRefs` lagging-follower catch-up). */
  def readRawFramesAfter(afterSeq: Long, maxFrames: Int): Vector[SharedLogFrame] = synchronized {
    val out   = Vector.newBuilder[SharedLogFrame]
    var count = 0
    val it    = segments.iterator
    while (it.hasNext && count < maxFrames) {
      val seg = it.next()
      if (seg.maxSeq > afterSeq) {
        val ch = openReadChannel(seg)
        try {
          var pos = 0L
          while (pos < seg.sizeBytes && count < maxFrames) {
            val (frame, nextPos) = readFrameAndAdvance(ch, pos)
            if (frame.seq > afterSeq) {
              out += frame
              count += 1
            }
            pos = nextPos
          }
        } finally if (ch ne activeChannel) ch.close()
      }
    }
    out.result()
  }

  /**
   * Raft Log Matching dirty-tail truncation: removes all frames with `seq >= fromSeq` via
   * `FileChannel.truncate` and segment deletion, rebuilding indexes for the truncated tail segment.
   */
  def truncateFrom(fromSeq: Long): Long = synchronized {
    if (fromSeq > highestSeq) 0L
    else {
      var removed = 0L
      closeActiveChannel()

      // Drop every segment whose baseSeq >= fromSeq entirely
      val kept = mutable.ArrayBuffer.empty[SegmentMeta]
      segments.foreach { seg =>
        if (seg.baseSeq >= fromSeq) {
          removed += seg.frameCount.toLong
          deleteSegmentFiles(seg)
        } else {
          kept += seg
        }
      }
      segments.clear()
      segments ++= kept

      // If the new tail segment contains frames >= fromSeq, truncate its `.wal` file precisely
      segments.lastOption.foreach { tail =>
        if (tail.maxSeq >= fromSeq) {
          val cutOffsetOpt = tail.seqOffsets.iterator
            .filter(_._1 >= fromSeq)
            .map(_._2)
            .minOption

          cutOffsetOpt.foreach { cutOffset =>
            val ch = FileChannel.open(tail.walPath, StandardOpenOption.READ, StandardOpenOption.WRITE)
            try {
              ch.truncate(cutOffset)
              if (syncOnAppend) ch.force(false)
            } finally ch.close()
            Files.deleteIfExists(tail.idxPath)
            Files.deleteIfExists(tail.subIdxPath)
            val oldCount = tail.frameCount
            val rebuilt  = scanSegmentFile(tail.baseSeq, tail.walPath, sealedSeg = false)
            removed += math.max(0, oldCount - rebuilt.frameCount).toLong
            segments.update(segments.size - 1, rebuilt)
          }
        }
      }

      // Rebuild global highestSeq, highestEpoch, epochBySeq, and sourceKeyIndex cleanly
      rebuildGlobalMaps()
      if (committedSeq > highestSeq) {
        committedSeq = highestSeq
        writeCommitMeta(committedSeq)
      }
      segments.lastOption.foreach { tail =>
        activeSegment = tail
        activeChannel = FileChannel.open(tail.walPath, StandardOpenOption.READ, StandardOpenOption.WRITE)
        activeChannel.position(tail.sizeBytes)
      }
      if (segments.isEmpty) activeSegment = null
      removed
    }
  }

  /**
   * $O(1)$ segment reclamation: rescues any control frames (`PROFILE / SCHEMA / BARRIER`) in sealed
   * segments strictly below `globalSafeFloor` into `pinned_control.wal`, then deletes the segment files.
   * Never drops the active tail segment.
   */
  def reclaimSealedSegments(globalSafeFloor: Long): Long = synchronized {
    if (segments.size <= 1) 0L
    else {
      var reclaimedFrames = 0L
      val toDrop          = mutable.ArrayBuffer.empty[SegmentMeta]
      var i               = 0
      while (i < segments.size - 1) {
        val seg = segments(i)
        if (seg.maxSeq < globalSafeFloor) toDrop += seg
        i += 1
      }

      if (toDrop.nonEmpty) {
        val pinnedPath = dir.resolve(PinnedFileName)
        val pinnedCh = FileChannel.open(
          pinnedPath,
          StandardOpenOption.CREATE,
          StandardOpenOption.WRITE,
          StandardOpenOption.APPEND
        )
        try {
          toDrop.foreach { seg =>
            val ch = openReadChannel(seg)
            try {
              var pos = 0L
              while (pos < seg.sizeBytes) {
                val (frame, nextPos) = readFrameAndAdvance(ch, pos)
                if (PekkoWalFrameCodec.isControlKind(frame.kind) && !pinnedFrames.contains(frame.seq)) {
                  writeFully(pinnedCh, ByteBuffer.wrap(PekkoWalFrameCodec.encodeFrame(frame)))
                  pinnedFrames.put(frame.seq, frame)
                  if (frame.sourceKey.nonEmpty) {
                    pinnedSourceKeys.put(frame.sourceKey, frame.seq -> frame.digest)
                  }
                }
                pos = nextPos
              }
            } finally ch.close()
            reclaimedFrames += seg.frameCount.toLong
            deleteSegmentFiles(seg)
          }
          if (syncOnAppend) pinnedCh.force(false)
        } finally pinnedCh.close()

        val dropSet = toDrop.map(_.baseSeq).toSet
        segments.filterInPlace(s => !dropSet.contains(s.baseSeq))
      }
      reclaimedFrames
    }
  }

  override def close(): Unit = synchronized {
    if (activeSegment != null && activeSegment.frameCount > 0) {
      persistSegmentIndexes(activeSegment)
    }
    closeActiveChannel()
  }

  private def shouldRoll(seg: SegmentMeta): Boolean =
    seg.sizeBytes >= maxSegmentBytes || seg.frameCount >= maxFramesPerSegment

  private def rollSegment(nextBaseSeq: Long): Unit = {
    if (activeSegment != null) {
      activeSegment.sealedSeg = true
      persistSegmentIndexes(activeSegment)
      closeActiveChannel()
    }
    val walPath    = segmentWalPath(dir, nextBaseSeq)
    val idxPath    = segmentIdxPath(dir, nextBaseSeq)
    val subIdxPath = segmentSubIdxPath(dir, nextBaseSeq)
    val ch = FileChannel.open(
      walPath,
      StandardOpenOption.CREATE,
      StandardOpenOption.READ,
      StandardOpenOption.WRITE
    )
    val meta = SegmentMeta(
      baseSeq = nextBaseSeq,
      maxSeq = nextBaseSeq - 1L,
      walPath = walPath,
      idxPath = idxPath,
      subIdxPath = subIdxPath,
      sizeBytes = 0L,
      frameCount = 0,
      sealedSeg = false,
      bloom = SegmentBloomFilter.empty(),
      sparseIdx = mutable.ArrayBuffer.empty,
      seqOffsets = mutable.HashMap.empty,
      subOffsets = mutable.HashMap.empty,
      sourceKeys = mutable.HashMap.empty,
      epochs = mutable.HashMap.empty,
      latestGroupBySub = mutable.HashMap.empty
    )
    segments += meta
    activeSegment = meta
    activeChannel = ch
  }

  private def persistSegmentIndexes(seg: SegmentMeta): Unit = {
    // 1. Write `.idx` sparse seq index
    val idxBuf = ByteBuffer.allocate(4 + seg.sparseIdx.size * 16)
    idxBuf.putInt(seg.sparseIdx.size)
    seg.sparseIdx.foreach { case (s, off) =>
      idxBuf.putLong(s)
      idxBuf.putLong(off)
    }
    idxBuf.flip()
    Files.write(seg.idxPath, idxBuf.array())

    // 2. Write `.subidx`: 4 KB BloomFilter + inverted per-subIdHash offset lists
    val totalPairs = seg.subOffsets.valuesIterator.map(_.size).sum
    val subBuf     = ByteBuffer.allocate(SegmentBloomFilter.SizeBytes + 4 + seg.subOffsets.size * 12 + totalPairs * 16)
    subBuf.put(seg.bloom.toBytes)
    subBuf.putInt(seg.subOffsets.size)
    seg.subOffsets.foreach { case (subHash, pairs) =>
      subBuf.putLong(subHash)
      subBuf.putInt(pairs.size)
      pairs.foreach { case (s, off) =>
        subBuf.putLong(s)
        subBuf.putLong(off)
      }
    }
    Files.write(seg.subIdxPath, subBuf.array())
    ()
  }

  private def recoverFromDisk(): Unit = {
    // 1. Recover pinned control frames
    val pinnedPath = dir.resolve(PinnedFileName)
    if (Files.exists(pinnedPath)) {
      val ch = FileChannel.open(pinnedPath, StandardOpenOption.READ)
      try {
        var pos  = 0L
        val size = ch.size()
        while (pos < size) {
          val (frame, nextPos) = readFrameAndAdvance(ch, pos)
          pinnedFrames.put(frame.seq, frame)
          if (frame.sourceKey.nonEmpty) pinnedSourceKeys.put(frame.sourceKey, frame.seq -> frame.digest)
          pos = nextPos
        }
      } finally ch.close()
    }

    // 2. Discover & sort all `seg_<baseSeq>.wal` files
    val walFiles =
      if (!Files.exists(dir)) Vector.empty[(Long, Path)]
      else {
        val stream = Files.list(dir)
        try {
          val buf = Vector.newBuilder[(Long, Path)]
          stream.forEach { p =>
            val name = p.getFileName.toString
            if (name.startsWith("seg_") && name.endsWith(".wal")) {
              val baseStr = name.stripPrefix("seg_").stripSuffix(".wal")
              scala.util.Try(baseStr.toLong).foreach(base => buf += (base -> p))
            }
          }
          buf.result().sortBy(_._1)
        } finally stream.close()
      }

    walFiles.zipWithIndex.foreach { case ((baseSeq, path), idx) =>
      val isSealed = idx < walFiles.size - 1
      val meta     = scanSegmentFile(baseSeq, path, sealedSeg = isSealed)
      segments += meta
    }

    rebuildGlobalMaps()
    committedSeq = math.min(readCommitMeta(), highestSeq)
    segments.lastOption.foreach { tail =>
      activeSegment = tail
      activeChannel = FileChannel.open(tail.walPath, StandardOpenOption.READ, StandardOpenOption.WRITE)
      activeChannel.position(tail.sizeBytes)
    }
  }

  private def scanSegmentFile(baseSeq: Long, walPath: Path, sealedSeg: Boolean): SegmentMeta = {
    val bloom      = SegmentBloomFilter.empty()
    val sparseIdx  = mutable.ArrayBuffer.empty[(Long, Long)]
    val seqOffsets = mutable.HashMap.empty[Long, Long]
    val subOffsets       = mutable.HashMap.empty[Long, mutable.ArrayBuffer[(Long, Long)]]
    val sourceKeys       = mutable.HashMap.empty[String, (Long, String)]
    val epochs           = mutable.HashMap.empty[Long, Long]
    val latestGroupBySub = mutable.HashMap.empty[String, Long]
    var maxSeq           = baseSeq - 1L
    var count      = 0
    var validBytes = 0L

    val ch = FileChannel.open(walPath, StandardOpenOption.READ, StandardOpenOption.WRITE)
    try {
      val fileSize = ch.size()
      var pos      = 0L
      var continue = true
      while (pos < fileSize && continue) {
        try {
          val (frame, nextPos) = readFrameAndAdvance(ch, pos)
          seqOffsets.put(frame.seq, pos)
          epochs.put(frame.seq, frame.epoch)
          if (frame.sourceKey.nonEmpty) sourceKeys.put(frame.sourceKey, frame.seq -> frame.digest)
          if (count % IndexStride == 0) sparseIdx.append(frame.seq -> pos)
          if (frame.subscriptionId.nonEmpty) {
            val h = PekkoWalFrameCodec.hash64(frame.subscriptionId)
            bloom.add(h)
            subOffsets.getOrElseUpdate(h, mutable.ArrayBuffer.empty).append(frame.seq -> pos)
            if (frame.kind == "GROUP") {
              val prevMax = latestGroupBySub.getOrElse(frame.subscriptionId, 0L)
              if (frame.seq > prevMax) latestGroupBySub.put(frame.subscriptionId, frame.seq)
            }
          }
          if (frame.seq > maxSeq) maxSeq = frame.seq
          count += 1
          validBytes = nextPos
          pos = nextPos
        } catch {
          case NonFatal(_) =>
            // Torn tail write from sudden crash: truncate cleanly at the last valid CRC32C boundary!
            ch.truncate(validBytes)
            continue = false
        }
      }
    } finally ch.close()

    SegmentMeta(
      baseSeq = baseSeq,
      maxSeq = maxSeq,
      walPath = walPath,
      idxPath = segmentIdxPath(dir, baseSeq),
      subIdxPath = segmentSubIdxPath(dir, baseSeq),
      sizeBytes = validBytes,
      frameCount = count,
      sealedSeg = sealedSeg,
      bloom = bloom,
      sparseIdx = sparseIdx,
      seqOffsets = seqOffsets,
      subOffsets = subOffsets,
      sourceKeys = sourceKeys,
      epochs = epochs,
      latestGroupBySub = latestGroupBySub
    )
  }

  private def rebuildGlobalMaps(): Unit = {
    highestSeq = 0L
    highestEpoch = 0L
    segments.foreach { seg =>
      if (seg.maxSeq > highestSeq) highestSeq = seg.maxSeq
      seg.epochs.valuesIterator.foreach { ep =>
        if (ep > highestEpoch) highestEpoch = ep
      }
    }
  }

  private def openReadChannel(seg: SegmentMeta): FileChannel =
    if ((activeSegment ne null) && seg.baseSeq == activeSegment.baseSeq && (activeChannel ne null) && activeChannel.isOpen)
      activeChannel
    else
      FileChannel.open(seg.walPath, StandardOpenOption.READ)

  private def readFrameAt(ch: FileChannel, offset: Long): SharedLogFrame =
    readFrameAndAdvance(ch, offset)._1

  private def readFrameAndAdvance(ch: FileChannel, offset: Long): (SharedLogFrame, Long) = {
    val hdrArr = new Array[Byte](PekkoWalFrameCodec.HeaderSize)
    readFullyAt(ch, ByteBuffer.wrap(hdrArr), offset)
    val header  = PekkoWalFrameCodec.decodeHeader(hdrArr)
    val bodyArr = new Array[Byte](header.bodyLen)
    readFullyAt(ch, ByteBuffer.wrap(bodyArr), offset + PekkoWalFrameCodec.HeaderSize)
    val frame = PekkoWalFrameCodec.decodeBody(header, bodyArr)
    (frame, offset + PekkoWalFrameCodec.HeaderSize + header.bodyLen)
  }

  private def closeActiveChannel(): Unit =
    if (activeChannel != null) {
      try activeChannel.close()
      finally activeChannel = null
    }

  private def deleteSegmentFiles(seg: SegmentMeta): Unit = {
    Files.deleteIfExists(seg.walPath)
    Files.deleteIfExists(seg.idxPath)
    Files.deleteIfExists(seg.subIdxPath)
    ()
  }

  private def writeCommitMeta(seq: Long): Unit = {
    val target = dir.resolve(CommitMetaFileName)
    val tmp    = dir.resolve(CommitMetaFileName + ".tmp")
    val buf    = ByteBuffer.allocate(16)
    buf.putInt(CommitMetaMagic)
    buf.putInt(CommitMetaVersion)
    buf.putLong(seq)
    buf.flip()
    val ch = FileChannel.open(
      tmp,
      StandardOpenOption.CREATE,
      StandardOpenOption.WRITE,
      StandardOpenOption.TRUNCATE_EXISTING)
    try {
      writeFully(ch, buf)
      if (syncOnAppend) ch.force(true)
    } finally ch.close()
    try Files.move(tmp, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
    catch {
      case _: java.nio.file.AtomicMoveNotSupportedException =>
        Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING)
    }
    ()
  }

  private def readCommitMeta(): Long = {
    val target = dir.resolve(CommitMetaFileName)
    if (!Files.exists(target)) 0L
    else
      try {
        val bytes = Files.readAllBytes(target)
        if (bytes.length < 16) 0L
        else {
          val buf = ByteBuffer.wrap(bytes)
          val magic = buf.getInt()
          val ver   = buf.getInt()
          val seq   = buf.getLong()
          if (magic == CommitMetaMagic && ver == CommitMetaVersion && seq >= 0L) seq else 0L
        }
      } catch {
        case NonFatal(_) => 0L
      }
  }
}

object PekkoWalSegmentStore {
  val IndexStride: Int        = 64
  val PinnedFileName: String  = "pinned_control.wal"
  val CommitMetaFileName: String = "commit.meta"
  private val CommitMetaMagic: Int   = 0x57414c43 // "WALC"
  private val CommitMetaVersion: Int = 1

  private[wal] final case class SegmentMeta(
      baseSeq: Long,
      var maxSeq: Long,
      walPath: Path,
      idxPath: Path,
      subIdxPath: Path,
      var sizeBytes: Long,
      var frameCount: Int,
      var sealedSeg: Boolean,
      bloom: SegmentBloomFilter,
      sparseIdx: mutable.ArrayBuffer[(Long, Long)],
      seqOffsets: mutable.HashMap[Long, Long],
      subOffsets: mutable.HashMap[Long, mutable.ArrayBuffer[(Long, Long)]],
      sourceKeys: mutable.HashMap[String, (Long, String)],
      epochs: mutable.HashMap[Long, Long],
      latestGroupBySub: mutable.HashMap[String, Long])

  def segmentWalPath(dir: Path, baseSeq: Long): Path    = dir.resolve(f"seg_$baseSeq%020d.wal")
  def segmentIdxPath(dir: Path, baseSeq: Long): Path    = dir.resolve(f"seg_$baseSeq%020d.idx")
  def segmentSubIdxPath(dir: Path, baseSeq: Long): Path = dir.resolve(f"seg_$baseSeq%020d.subidx")

  private def writeFully(ch: FileChannel, buf: ByteBuffer): Unit =
    while (buf.hasRemaining) {
      ch.write(buf)
    }

  private def readFullyAt(ch: FileChannel, buf: ByteBuffer, startOffset: Long): Unit = {
    var off = startOffset
    while (buf.hasRemaining) {
      val n = ch.read(buf, off)
      if (n < 0) throw new java.io.EOFException(s"unexpected EOF at WAL offset $off")
      off += n
    }
  }
}
