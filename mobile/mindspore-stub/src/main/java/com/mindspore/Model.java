package com.mindspore;

import com.mindspore.config.MSContext;
import java.nio.MappedByteBuffer;
import java.util.List;

/** Stand-in, see build.gradle.kts. */
public class Model {
    public boolean build(MappedByteBuffer buffer, int modelType, MSContext context) { throw new UnsupportedOperationException(); }
    public boolean predict() { throw new UnsupportedOperationException(); }
    public List<MSTensor> getInputs() { throw new UnsupportedOperationException(); }
    public List<MSTensor> getOutputs() { throw new UnsupportedOperationException(); }
    public void free() { throw new UnsupportedOperationException(); }
}
