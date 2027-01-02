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

package org.apache.hadoop.ozone.om;

import static org.apache.hadoop.ozone.om.lock.OzoneManagerLock.LeveledResource.BUCKET_LOCK;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.Collections;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.apache.hadoop.hdds.client.RatisReplicationConfig;
import org.apache.hadoop.hdds.conf.OzoneConfiguration;
import org.apache.hadoop.hdds.protocol.proto.HddsProtos.ReplicationFactor;
import org.apache.hadoop.hdds.utils.TransactionInfo;
import org.apache.hadoop.ozone.MiniOzoneCluster;
import org.apache.hadoop.ozone.MiniOzoneHAClusterImpl;
import org.apache.hadoop.ozone.client.BucketArgs;
import org.apache.hadoop.ozone.client.OzoneClient;
import org.apache.hadoop.ozone.om.helpers.BucketLayout;
import org.apache.hadoop.ozone.om.helpers.OmKeyArgs;
import org.apache.hadoop.ozone.om.protocol.OzoneManagerProtocol;
import org.apache.ratis.util.UncheckedAutoCloseable;
import org.junit.jupiter.api.Test;

/** Exercise direct apply and native read snapshots with actual Ratis and OM clients. */
class TestOMDirectWrite {
  private static final String VOLUME = "direct-volume";
  private static final String BUCKET = "direct-bucket";

  @Test
  void testDirectApplyAndRestart() throws Exception {
    OzoneConfiguration conf = new OzoneConfiguration();
    conf.setBoolean("ozone.om.db.direct.write.enabled", true);
    MiniOzoneHAClusterImpl.Builder builder = MiniOzoneCluster.newHABuilder(conf)
        .setOMServiceId("direct-om").setNumOfOzoneManagers(3);
    builder.withoutDatanodes();
    try (MiniOzoneHAClusterImpl cluster = builder.build()) {
      cluster.waitForClusterToBeReady();
      OzoneManager leader = cluster.waitForLeaderOM();
      OMMetadataManager metadata = leader.getMetadataManager();
      assertTrue(metadata.isDirectWriteEnabled());
      OmKeyArgs key = new OmKeyArgs.Builder().setVolumeName(VOLUME).setBucketName(BUCKET).setKeyName("test-key")
          .setReplicationConfig(RatisReplicationConfig.getInstance(ReplicationFactor.THREE))
          .setAcls(Collections.emptyList()).setLocationInfoList(Collections.emptyList()).build();
      String bucket = metadata.getBucketKey(VOLUME, BUCKET);
      String dbKey = metadata.getOzoneKey(VOLUME, BUCKET, key.getKeyName());
      long committed;
      try (OzoneClient client = cluster.newClient()) {
        client.getObjectStore().createVolume(VOLUME);
        client.getObjectStore().getVolume(VOLUME).createBucket(BUCKET,
            BucketArgs.newBuilder().setBucketLayout(BucketLayout.OBJECT_STORE).build());
        OzoneManagerProtocol rpc = client.getProxy().getOzoneManagerClient();
        long session = rpc.openKey(key).getId();
        String openKey = metadata.getOpenKey(VOLUME, BUCKET, key.getKeyName(), session);
        long opened = TransactionInfo.readTransactionInfo(metadata).getTransactionIndex();
        try (UncheckedAutoCloseable ignored = metadata.getStore().openReadSnapshot()) {
          assertTrue(metadata.getOpenKeyTable(BucketLayout.OBJECT_STORE).isExist(openKey));
          rpc.commitKey(key, session);
          // Each RPC pins its own view and can read the committed state while a writer holds the bucket lock.
          ExecutorService reader = Executors.newSingleThreadExecutor();
          metadata.getLock().acquireWriteLock(BUCKET_LOCK, VOLUME, BUCKET);
          try {
            assertEquals(1L, reader.submit(() -> rpc.getBucketInfo(VOLUME, BUCKET).getUsedNamespace())
                .get(10, TimeUnit.SECONDS));
            assertEquals(key.getKeyName(), reader.submit(() -> rpc.lookupKey(key).getKeyName())
                .get(10, TimeUnit.SECONDS));
          } finally {
            metadata.getLock().releaseWriteLock(BUCKET_LOCK, VOLUME, BUCKET);
            reader.shutdownNow();
          }
          assertEquals(0, metadata.getBucketTable().get(bucket).getUsedNamespace());
          assertNull(metadata.getKeyTable(BucketLayout.OBJECT_STORE).get(dbKey));
          assertTrue(metadata.getOpenKeyTable(BucketLayout.OBJECT_STORE).isExist(openKey));
          assertEquals(opened, TransactionInfo.readTransactionInfo(metadata).getTransactionIndex());
        }
        assertFalse(metadata.getOpenKeyTable(BucketLayout.OBJECT_STORE).isExist(openKey));
        committed = TransactionInfo.readTransactionInfo(metadata).getTransactionIndex();
        assertTrue(committed > opened);
        assertEquals(1, rpc.listKeys(VOLUME, BUCKET, null, "test-", 10).getKeys().size());
        assertEquals(1, metadata.countLiveBuckets());
        assertFalse(metadata.getBucketTable().cacheIterator().hasNext());
        assertFalse(metadata.getVolumeTable().cacheIterator().hasNext());
      }
      leader.awaitDoubleBufferFlush();
      cluster.restartOzoneManager();
      OMMetadataManager reopened = cluster.waitForLeaderOM().getMetadataManager();
      assertTrue(TransactionInfo.readTransactionInfo(reopened).getTransactionIndex() >= committed);
      assertEquals(1, reopened.listVolumes(null, VOLUME, null, 10).size());
      assertEquals(1, reopened.listBuckets(VOLUME, null, "direct-", 10, false).size());
      assertEquals(key.getKeyName(), reopened.getKeyTable(BucketLayout.OBJECT_STORE).get(dbKey).getKeyName());
    }
  }
}
