package com.rvc.app

import java.util.concurrent.atomic.AtomicLong
import kotlin.math.PI
import kotlin.math.cos

/** Pure-JVM single-producer/single-consumer audio rings. */
class InputSpscRing(
    val slotCount: Int = 64,
    val slotSamples: Int = 960,
    val dropBatchSlots: Int = 11,
) {
    private val slots: Array<FloatArray>
    private val lengths: IntArray
    private val writeIndex = AtomicLong(0)
    private val readIndex = AtomicLong(0)
    private val overruns = AtomicLong(0)
    private val dropped = AtomicLong(0)
    private val peak = AtomicLong(0)
    /** T-189：这一格和前一格之间缺了一截录音。 */
    private val torn: BooleanArray
    private var tearing = false
    /** T-220：每一格最后一个样本之后的录音位置，见 [com.rvc.app.ownvoice.HeardAt]。 */
    private val ends: LongArray
    /** 刚 [poll] 出来的这一格录到哪里为止。只有读的那条线程看。 */
    var polledEnd = com.rvc.app.ownvoice.HeardAt.NONE
        private set
    /** 读到现在一共断过几次。只有读的那条线程看。 */
    var breaks = 0L
        private set
    init { require(slotCount>1&&slotSamples>0&&dropBatchSlots>0);slots=Array(slotCount){FloatArray(slotSamples)};lengths=IntArray(slotCount);torn=BooleanArray(slotCount);ends=LongArray(slotCount) }
    fun offer(src:FloatArray,len:Int=src.size):Boolean = offer(src,0,len)
    fun offer(src:FloatArray,offset:Int,len:Int,end:Long=com.rvc.app.ownvoice.HeardAt.NONE):Boolean {
        require(offset>=0&&len in 0..slotSamples&&offset+len<=src.size)
        val w=writeIndex.get();val r=readIndex.get();val used=(w-r).coerceAtLeast(0L)
        if(used>=slotCount){overruns.incrementAndGet();tearing=true;return false}
        val slot=(w%slotCount).toInt();if(len>0)System.arraycopy(src,offset,slots[slot],0,len);lengths[slot]=len;torn[slot]=tearing;ends[slot]=end;tearing=false
        writeIndex.lazySet(w+1);updatePeak(used+1);return true
    }
    /** 写的那条线程调：换了麦克风之类，下一格和前面的接不上。 */
    fun tear() { tearing=true }
    fun poll(dst:FloatArray):Int {
        val r=readIndex.get();if(r>=writeIndex.get())return 0
        val slot=(r%slotCount).toInt();val n=minOf(lengths[slot],dst.size)
        if(torn[slot])breaks++
        polledEnd=ends[slot]
        if(n>0)System.arraycopy(slots[slot],0,dst,0,n)
        readIndex.lazySet(r+1);return n
    }
    /** Consumer-only: producer never mutates readIndex, preserving strict SPSC ownership. */
    fun skipOldest(count:Int=dropBatchSlots):Int {
        require(count>=0);val r=readIndex.get();val available=(writeIndex.get()-r).coerceAtLeast(0L).toInt()
        val n=minOf(count,available);if(n>0){readIndex.lazySet(r+n);dropped.addAndGet(n.toLong());breaks++};return n
    }
    fun bufferedSlots():Int=(writeIndex.get()-readIndex.get()).coerceAtLeast(0L).toInt().coerceAtMost(slotCount)
    fun bufferedMs(sampleRate:Int=48_000):Int=(bufferedSlots().toLong()*slotSamples*1000/sampleRate).toInt()
    fun peakBufferedMs(sampleRate:Int=48_000):Int=(peak.get()*slotSamples*1000/sampleRate).toInt()
    fun overrunCount():Long=overruns.get()
    fun droppedSlots():Long=dropped.get()
    private fun updatePeak(v:Long){while(true){val old=peak.get();if(v<=old||peak.compareAndSet(old,v))return}}
}

/** Producer is inference; playback is the sole consumer. */
class OutputSpscRing(val capacitySamples:Int=65_536,val fadeSamples:Int=480) {
    private val data:FloatArray
    private val writeIndex=AtomicLong(0);private val readIndex=AtomicLong(0)
    private val overruns=AtomicLong(0);private val underruns=AtomicLong(0);private val peak=AtomicLong(0)
    private var lastSample=0f;private var needsFadeIn=false
    init{require(capacitySamples>1&&fadeSamples>0);data=FloatArray(capacitySamples)}
    fun write(src:FloatArray,offset:Int=0,len:Int=src.size):Int {
        require(offset>=0&&len>=0&&offset+len<=src.size)
        val w=writeIndex.get();val r=readIndex.get();val used=(w-r).coerceAtLeast(0L).toInt().coerceAtMost(capacitySamples)
        val n=minOf(len,capacitySamples-used);if(n<len)overruns.addAndGet((len-n).toLong())
        for(i in 0 until n)data[((w+i)%capacitySamples).toInt()]=src[offset+i]
        if(n>0)writeIndex.lazySet(w+n);updatePeak(used+n);return n
    }
    fun read(dst:FloatArray,offset:Int=0,len:Int=dst.size):Int {
        require(offset>=0&&len>=0&&offset+len<=dst.size);if(len==0)return 0
        val r=readIndex.get();val available=(writeIndex.get()-r).coerceAtLeast(0L).toInt().coerceAtMost(capacitySamples);val take=minOf(available,len)
        if(take>0){val f=if(needsFadeIn)minOf(fadeSamples,take)else 0
            for(i in 0 until take){val v=data[((r+i)%capacitySamples).toInt()];dst[offset+i]=if(i<f)v*cosineIn(i,f)else v}
            lastSample=dst[offset+take-1];readIndex.lazySet(r+take);needsFadeIn=false}
        if(take<len){underruns.incrementAndGet();val missing=len-take;val f=minOf(fadeSamples,missing)
            for(i in 0 until missing){val g=if(i<f)(.5*(1+cos(PI*(i+1.0)/f))).toFloat()else 0f;dst[offset+take+i]=lastSample*g}
            lastSample=if(missing>=fadeSamples)0f else dst[offset+len-1];needsFadeIn=true}
        return take
    }
    /** Consumer-only stale-audio discard; the next retained audio fades in from silence. */
    fun discardOldest(count:Int):Int {
        require(count >= 0)
        val r=readIndex.get();val available=(writeIndex.get()-r).coerceAtLeast(0L).toInt().coerceAtMost(capacitySamples)
        val dropped=minOf(count,available)
        if(dropped>0){readIndex.lazySet(r+dropped);lastSample=0f;needsFadeIn=true}
        return dropped
    }
    /** T-215，只由读的那条线程调：往后 [count] 个样本都在、而且都不超过 [peak]。不够这么多就是没法确认，算不安静。 */
    fun quietAhead(count:Int,peak:Float):Boolean {
        val r=readIndex.get();if(writeIndex.get()-r<count)return false
        for(i in 0 until count){val v=data[((r+i)%capacitySamples).toInt()];if(!(v<=peak&&v>=-peak))return false}
        return true
    }
    /**
     * T-215，只由读的那条线程调：跳过 [skip] 个样本，取满 [dst]。开头 [fadeSamples] 个从没跳过的声音过渡到跳过以后的，接口处不会咔哒。
     * 不够取、或者正要从静音淡入时一个都不动，返回 0。
     */
    fun readSkipping(dst:FloatArray,skip:Int):Int {
        require(skip>=0&&dst.isNotEmpty())
        val r=readIndex.get();if(needsFadeIn||writeIndex.get()-r<skip.toLong()+dst.size)return 0
        val f=minOf(fadeSamples,dst.size)
        for(i in dst.indices){val v=data[((r+skip+i)%capacitySamples).toInt()]
            dst[i]=if(i<f){val g=cosineIn(i,f);data[((r+i)%capacitySamples).toInt()]*(1f-g)+v*g}else v}
        lastSample=dst[dst.size-1];readIndex.lazySet(r+skip+dst.size)
        return dst.size
    }
    /** 一共写进来过多少，见 [dropTo]。 */
    fun written():Long=writeIndex.get()
    /** T-205，只由读的那条线程调：下一个要读的样本是写进来的第几个。 */
    fun consumed():Long=readIndex.get()
    /** T-196，只由读的那条线程调：[position] 以前写的都不要了，之后接着播的从静音淡入。 */
    fun dropTo(position:Long) {
        val to=minOf(position,writeIndex.get());if(to>readIndex.get())readIndex.lazySet(to)
        hush()
    }
    /** T-196，只由读的那条线程调：忘掉最后一个样本，不再淡出它；下一段从静音淡入。 */
    fun hush(){lastSample=0f;needsFadeIn=true}
    fun bufferedSamples():Int=(writeIndex.get()-readIndex.get()).coerceAtLeast(0L).toInt().coerceAtMost(capacitySamples)
    fun bufferedMs(sampleRate:Int=48_000):Int=(bufferedSamples().toLong()*1000/sampleRate).toInt()
    fun peakBufferedMs(sampleRate:Int=48_000):Int=(peak.get()*1000/sampleRate).toInt()
    fun overrunCount():Long=overruns.get();fun underrunCount():Long=underruns.get()
    private fun cosineIn(i:Int,n:Int)=(.5*(1-cos(PI*i/n))).toFloat()
    private fun updatePeak(v:Int){while(true){val old=peak.get();if(v<=old||peak.compareAndSet(old,v.toLong()))return}}
}

data class ThreadingMetricsSnapshot(
    val threadingMode:String="single",val inputOverruns:Long=0,val inputDroppedSlots:Long=0,
    val outputOverruns:Long=0,val outputUnderruns:Long=0,val inRingMs:Int=0,val outRingMs:Int=0,
    val inRingPeakMs:Int=0,val outRingPeakMs:Int=0,
    /** B05：本机 AudioTrack 补写统计（只读快照）。 */
    val localShortWrites:Long=0,val localDroppedSamples:Long=0,val localWriteError:Int=0,val localOutputSuspended:Boolean=false,
)
