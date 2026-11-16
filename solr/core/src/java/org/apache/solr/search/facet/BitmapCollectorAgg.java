package org.apache.solr.search.facet;

import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.util.Arrays;
import java.util.Objects;
import java.util.function.IntFunction;

import org.apache.lucene.index.DocValues;
import org.apache.lucene.index.LeafReader;
import org.apache.lucene.index.LeafReaderContext;
import org.apache.lucene.index.NumericDocValues;
import org.apache.lucene.index.SortedNumericDocValues;
import org.apache.lucene.index.SortedSetDocValues;
import org.apache.lucene.queries.function.ValueSource;
import org.apache.lucene.util.BytesRef;
import org.apache.solr.common.util.SimpleOrderedMap;
import org.apache.solr.schema.SchemaField;
import org.apache.solr.search.FunctionQParser;
import org.apache.solr.search.SyntaxError;
import org.apache.solr.search.ValueSourceParser;
import org.roaringbitmap.buffer.ImmutableRoaringBitmap;
import org.roaringbitmap.buffer.MutableRoaringBitmap;

public class BitmapCollectorAgg extends AggValueSource {

  private static final String KEY = "bitmap";

  private final SchemaField schemaField;

  public static class Parser extends ValueSourceParser {
    @Override
    public ValueSource parse(FunctionQParser fp) throws SyntaxError {
      String fieldName = fp.parseArg();
      if (fieldName == null || fieldName.isEmpty()) {
        throw new SyntaxError("bitmapcollector: missing field name");
      }
      SchemaField schemaField = fp.getReq().getCore().getLatestSchema().getField(fieldName);
      if (schemaField == null) {
        throw new SyntaxError("bitmapcollector: field '" + fieldName + "' doesn't exist in schema");
      } else if (!schemaField.hasDocValues()) {
        throw new SyntaxError("bitmapcollector: field '" + fieldName + "' must have doc-values enabled");
      } else if (schemaField.getType().getNumberType() == null) {
        throw new SyntaxError("bitmapcollector: field '" + fieldName + "' must be numeric");
      }
      return new BitmapCollectorAgg(schemaField);
    }
  }

  public BitmapCollectorAgg(SchemaField schemaField) {
    super("bitmapcollector");
    this.schemaField = schemaField;
  }

  @Override
  public SlotAcc createSlotAcc(FacetContext fcontext, int numDocs, int numSlots) throws IOException {
    if (!schemaField.multiValued()) {
      return new SingleValueNumericSlotAcc(fcontext, schemaField, numSlots);
    } else if (schemaField.getType().isPointField()) {
      return new MultiValueSortedNumericSlotAcc(fcontext, schemaField, numSlots);
    }
    return new MultiValueSortedSetSlotAcc(fcontext, schemaField, numSlots);
  }

  @Override
  public FacetMerger createFacetMerger(Object prototype) {
    return new Merger();
  }

  @Override
  public String description() {
    return name + "(" + schemaField.getName() + ")";
  }

  @Override
  public int hashCode() {
    return Objects.hash(getClass(), schemaField);
  }

  @Override
  public boolean equals(Object o) {
    if (this == o) {
      return true;
    }
    if (!(o instanceof BitmapCollectorAgg)) {
      return false;
    }
    BitmapCollectorAgg that = (BitmapCollectorAgg) o;
    return Objects.equals(schemaField, that.schemaField);
  }

  private static class SingleValueNumericSlotAcc extends BitmapSlotAcc {

    private NumericDocValues values;

    public SingleValueNumericSlotAcc(FacetContext fcontext, SchemaField sf, int numSlots) throws IOException {
      super(fcontext, sf, numSlots);
    }

    @Override
    public void initializeIterator(LeafReader reader) throws IOException {
      values = DocValues.getNumeric(reader, sf.getName());
    }

    @Override
    protected void collectValues(int doc, int slot) throws IOException {
      result[slot].add((int) values.longValue());
    }

    @Override
    protected boolean advanceExact(int doc) throws IOException {
      return values.advanceExact(doc);
    }
  }

  private static class MultiValueSortedNumericSlotAcc extends BitmapSlotAcc {

    private SortedNumericDocValues values;

    public MultiValueSortedNumericSlotAcc(FacetContext fcontext, SchemaField sf, int numSlots) throws IOException {
      super(fcontext, sf, numSlots);
    }

    @Override
    public void initializeIterator(LeafReader reader) throws IOException {
      values = DocValues.getSortedNumeric(reader, sf.getName());
    }

    @Override
    protected void collectValues(int doc, int slot) throws IOException {
      int count = values.docValueCount();
      for (int i = 0; i < count; i++) {
        result[slot].add((int) values.nextValue());
      }
    }

    @Override
    protected boolean advanceExact(int doc) throws IOException {
      return values.advanceExact(doc);
    }
  }

  private static class MultiValueSortedSetSlotAcc extends BitmapSlotAcc {

    private SortedSetDocValues values;

    public MultiValueSortedSetSlotAcc(FacetContext fcontext, SchemaField sf, int numSlots) throws IOException {
      super(fcontext, sf, numSlots);
    }

    @Override
    public void initializeIterator(LeafReader reader) throws IOException {
      values = DocValues.getSortedSet(reader, sf.getName());
    }

    @Override
    protected void collectValues(int doc, int slot) throws IOException {
      long ord;
      while ((ord = values.nextOrd()) != SortedSetDocValues.NO_MORE_ORDS) {
        BytesRef term = values.lookupOrd(ord);
        Number value = (Number) sf.getType().toObject(sf, term);
        result[slot].add(value.intValue());
      }
    }

    @Override
    protected boolean advanceExact(int doc) throws IOException {
      return values.advanceExact(doc);
    }
  }

  private abstract static class BitmapSlotAcc extends DocValuesAcc {

    protected MutableRoaringBitmap[] result;

    public BitmapSlotAcc(FacetContext fcontext, SchemaField sf, int numSlots) throws IOException {
        super(fcontext, sf);
        result = new MutableRoaringBitmap[numSlots];
    }

    @Override
    public void setNextReader(LeafReaderContext readerContext) throws IOException {
      super.setNextReader(readerContext);
      initializeIterator(readerContext.reader());
    }

    public abstract void initializeIterator(LeafReader reader) throws IOException;

    @Override
    public void collect(int doc, int slot, IntFunction<SlotContext> slotContext) throws IOException {
      if (advanceExact(doc)) {
        if (result[slot] == null) {
          result[slot] = new MutableRoaringBitmap();
        }
        collectValues(doc, slot);
      }
    }

    @Override
    public int compare(int slotA, int slotB) {
      return Integer.compare(slotA, slotB);
    }

    @Override
    public Object getValue(int slotNum) {
      byte[] serialised;
      if (result[slotNum] != null) {
        result[slotNum].runOptimize();
        serialised = bitmapToBytes(result[slotNum]);
      } else {
        serialised = new byte[0];
      }
      SimpleOrderedMap map = new SimpleOrderedMap();
      map.add(KEY, serialised);
      return map;
    }

    @Override
    public void reset() {
      Arrays.fill(result, null);
    }

    @Override
    public void resize(Resizer resizer) {
      result = resizer.resize(result, null);
    }
  }

  public static class Merger extends FacetMerger {

    private final MutableRoaringBitmap combined = new MutableRoaringBitmap();

    @Override
    public void merge(Object facetResult, Context mcontext) {
      if (facetResult instanceof SimpleOrderedMap) {
        byte[] bitmapBytes = (byte[]) ((SimpleOrderedMap) facetResult).get(KEY);
        if (bitmapBytes.length != 0) {
          combined.or(new ImmutableRoaringBitmap(ByteBuffer.wrap(bitmapBytes)));
        }
      }
    }

    @Override
    public void finish(Context mcontext) {
      // never called
    }

    @Override
    public Object getMergedResult() {
      combined.runOptimize();
      SimpleOrderedMap map = new SimpleOrderedMap();
      map.add(KEY, bitmapToBytes(combined));
      return map;
    }
  }

  private static byte[] bitmapToBytes(MutableRoaringBitmap bitmap) {
    ByteArrayOutputStream bos = new ByteArrayOutputStream(bitmap.serializedSizeInBytes());
    DataOutputStream dos = new DataOutputStream(bos);
    try {
      bitmap.serialize(dos);
      dos.close();
      return bos.toByteArray();
    } catch (IOException ioe) {
      throw new RuntimeException("Failed to serialise RoaringBitmap to bytes", ioe);
    }
  }

}
