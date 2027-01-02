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

import org.apache.hadoop.hdds.utils.db.RocksDatabaseException;
import org.apache.ratis.util.UncheckedAutoCloseable;
import org.rocksdb.ReadOptions;
import org.rocksdb.Snapshot;

/**
 * Managed {@link ReadOptions}.
 */
public class ManagedReadOptions extends ReadOptions {
  private final UncheckedAutoCloseable leakTracker = track(this);
  private UncheckedAutoCloseable releaseSnapshot;

  /** Own a read snapshot for the lifetime of these options. The caller must keep the DB open. */
  public void pinSnapshot(ManagedRocksDB db) throws RocksDatabaseException {
    if (releaseSnapshot != null) {
      throw new IllegalStateException("A read snapshot is already pinned");
    }
    final Snapshot snapshot = db.get().getSnapshot();
    if (snapshot == null) {
      throw new RocksDatabaseException("RocksDB does not support snapshots for this database");
    }
    releaseSnapshot = () -> db.get().releaseSnapshot(snapshot);
    setSnapshot(snapshot);
  }

  @Override
  public void close() {
    try {
      super.close();
      if (releaseSnapshot != null) {
        releaseSnapshot.close();
        releaseSnapshot = null;
      }
    } finally {
      leakTracker.close();
    }
  }
}
