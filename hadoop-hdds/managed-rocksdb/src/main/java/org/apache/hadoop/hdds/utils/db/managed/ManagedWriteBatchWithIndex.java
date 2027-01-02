/*
 * Licensed to the Apache Software Foundation (ASF) under one or more
 * contributor license agreements. See the NOTICE file distributed with
 * this work for additional information regarding copyright ownership.
 * The ASF licenses this file to You under the Apache License, Version 2.0
 * (the "License"); you may not use this file except in compliance with
 * the License. You may obtain a copy of the License at
 *
 *      http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package org.apache.hadoop.hdds.utils.db.managed;

import static org.apache.hadoop.hdds.utils.db.managed.ManagedRocksObjectUtils.track;

import org.apache.ratis.util.UncheckedAutoCloseable;
import org.rocksdb.ColumnFamilyHandle;
import org.rocksdb.RocksDBException;
import org.rocksdb.RocksIterator;
import org.rocksdb.WriteBatch;
import org.rocksdb.WriteBatchWithIndex;

/**
 * Indexed write batch with overwrite mode for merged iteration.
 */
public class ManagedWriteBatchWithIndex extends WriteBatchWithIndex {
  private final UncheckedAutoCloseable leakTracker = track(this);

  public ManagedWriteBatchWithIndex() {
    super(true);
  }

  /** The merged iterator takes ownership of the base iterator and holds a reference to this index. */
  public ManagedRocksIterator iterator(ManagedRocksDB db, ColumnFamilyHandle family, ManagedReadOptions options,
      UncheckedAutoCloseable release) {
    try (RocksIterator base = db.get().newIterator(family, options)) {
      return ManagedRocksIterator.managed(newIteratorWithBase(family, base, options), release);
    }
  }

  /** The writer may modify the sequence header, so give it private bytes. */
  public ManagedWriteBatch copyForWrite() throws RocksDBException {
    try (WriteBatch view = getWriteBatch()) {
      return new ManagedWriteBatch(view.data());
    }
  }

  @Override
  public void close() {
    try {
      super.close();
    } finally {
      leakTracker.close();
    }
  }
}
