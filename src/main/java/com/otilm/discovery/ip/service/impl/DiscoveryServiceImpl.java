package com.otilm.discovery.ip.service.impl;

import com.otilm.api.exception.NotFoundException;
import com.otilm.api.model.common.attribute.common.AttributeType;
import com.otilm.api.model.common.attribute.common.MetadataAttribute;
import com.otilm.api.model.common.attribute.common.content.AttributeContentType;
import com.otilm.api.model.common.attribute.common.properties.MetadataAttributeProperties;
import com.otilm.api.model.common.attribute.v2.MetadataAttributeV2;
import com.otilm.api.model.common.attribute.v2.content.IntegerAttributeContentV2;
import com.otilm.api.model.common.attribute.v2.content.StringAttributeContentV2;
import com.otilm.api.model.connector.discovery.DiscoveryDataRequestDto;
import com.otilm.api.model.connector.discovery.DiscoveryProviderDto;
import com.otilm.api.model.connector.discovery.DiscoveryRequestDto;
import com.otilm.api.model.core.discovery.DiscoveryStatus;
import com.otilm.core.util.AttributeDefinitionUtils;
import com.otilm.discovery.ip.dao.Certificate;
import com.otilm.discovery.ip.dao.DiscoveryHistory;
import com.otilm.discovery.ip.dto.ConnectionResponse;
import com.otilm.discovery.ip.repository.CertificateRepository;
import com.otilm.discovery.ip.service.ConnectionService;
import com.otilm.discovery.ip.service.DiscoveryHistoryService;
import com.otilm.discovery.ip.service.DiscoveryService;
import com.otilm.discovery.ip.util.DiscoverIpHandler;
import com.otilm.discovery.ip.util.TargetEnumeration;
import java.io.IOException;
import java.security.KeyManagementException;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.cert.CertificateEncodingException;
import java.security.cert.X509Certificate;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Collections;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicLong;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Pageable;
import org.springframework.data.domain.Sort;
import org.springframework.scheduling.annotation.Async;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

@Service
@Transactional
public class DiscoveryServiceImpl implements DiscoveryService {

    private static final Logger logger = LoggerFactory.getLogger(DiscoveryServiceImpl.class);

    private ConnectionService connectionService;
    private CertificateRepository certificateRepository;
    private DiscoveryHistoryService discoveryHistoryService;

    @Autowired
    public void setConnectionService(ConnectionService connectionService) {
        this.connectionService = connectionService;
    }

    @Autowired
    public void setCertificateRepository(CertificateRepository certificateRepository) {
        this.certificateRepository = certificateRepository;
    }

    @Autowired
    public void setDiscoveryHistoryService(DiscoveryHistoryService discoveryHistoryService) {
        this.discoveryHistoryService = discoveryHistoryService;
    }

    @Override
    public DiscoveryProviderDto getProviderDtoData(DiscoveryDataRequestDto request, DiscoveryHistory history) {
        DiscoveryProviderDto dto = new DiscoveryProviderDto();
        dto.setUuid(history.getUuid());
        dto.setName(history.getName());
        dto.setStatus(history.getStatus());
        dto.setMeta(AttributeDefinitionUtils.deserialize(history.getMeta(), MetadataAttribute.class));
        if (history.getStatus() == DiscoveryStatus.IN_PROGRESS) {
            // Results are withheld until the run finishes, and Core polls until then, so the poll does not count them.
            dto.setCertificateData(new ArrayList<>());
            dto.setTotalCertificatesDiscovered(0);
        } else {
            // A count, not a list: the full base64 content of every certificate is not needed to produce a number.
            dto.setTotalCertificatesDiscovered((int) certificateRepository.countByDiscoveryId(history.getId()));
            Pageable page = PageRequest
                    .of(request.getPageNumber() <= 0 ? 0 : request.getPageNumber() - 1, request.getItemsPerPage(),
                            Sort.by(Sort.Direction.ASC, "id"));
            dto
                    .setCertificateData(certificateRepository
                            .findAllByDiscoveryId(history.getId(), page)
                            .stream()
                            .map(Certificate::mapToDto)
                            .toList());
        }
        return dto;
    }

    @Override
    public void deleteDiscovery(String uuid) throws NotFoundException {
        DiscoveryHistory discoveryHistory = discoveryHistoryService.getHistoryByUuid(uuid);
        certificateRepository.deleteAllByDiscoveryId(discoveryHistory.getId());
        discoveryHistoryService.deleteHistory(discoveryHistory);
    }

    @Override
    @Async
    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    public void discoverCertificate(DiscoveryRequestDto request, DiscoveryHistory history) throws NotFoundException {
        try {
            discoverCertificatesInternal(request, history);
        } catch (Exception e) {
            logger.error("Discovery failed for the request with name {}: {}", request.getName(), e.getMessage(), e);
            history.setStatus(DiscoveryStatus.FAILED);
            history.setMeta(AttributeDefinitionUtils.serialize(getReasonMeta(e.getMessage())));
            discoveryHistoryService.setHistory(history);
        }
    }

    private void discoverCertificatesInternal(DiscoveryRequestDto request, DiscoveryHistory history) {
        logger.info("Discovery initiated for the request with name {}", request.getName());
        TargetEnumeration targets = DiscoverIpHandler.getTargets(request);
        // Long, like the target count they are drawn from: an int wraps past 2.1 billion and would report a
        // negative total for a scan the enumeration can now express.
        AtomicLong successUrlCount = new AtomicLong(0);
        AtomicLong failedUrlCount = new AtomicLong(0);
        AtomicLong foundCertsCount = new AtomicLong(0);
        Set<String> uniqueCerts = Collections.synchronizedSet(new HashSet<>()); // Thread-safe set

        boolean failed = false;
        List<Future<?>> futures = new ArrayList<>();
        // Bounded here, not only at the validation endpoint: the discovery endpoint starts a scan without calling
        // that endpoint, and the batch below is this loop's only backpressure.
        int maxThreads = AttributeServiceImpl
                .validateParallelExecutions(
                        AttributeServiceImpl.getParallelExecutionsDataAttributeContentValue(request.getAttributes()));
        try (ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor()) {
            for (long i = 0; i < targets.size(); i++) {
                String url = targets.target(i);
                futures.add(executor.submit(() -> {
                    logger.debug("Discovering certificate for {}", url);
                    try {
                        processCertificatesForUrl(url, history.getId(), uniqueCerts, foundCertsCount);
                        successUrlCount.incrementAndGet();
                    } catch (Exception e) {
                        logger.error("Unable to process data or URL {}: {}", url, e.getMessage());
                        failedUrlCount.incrementAndGet();
                    }
                }));

                // Not equality: a batch that overshoots its size still drains, where an equality check that is
                // ever missed never drains again.
                if (futures.size() >= maxThreads) {
                    awaitBatch(futures, history.getName());
                }
            }
            if (!futures.isEmpty()) {
                awaitBatch(futures, history.getName());
            }
        } catch (Exception e) {
            failed = true;
            logger.error("An error occurred during discovery: {}", e.getMessage());
            if (e instanceof InterruptedException) {
                Thread.currentThread().interrupt();
            }
        } finally {
            logger
                    .info("Discovery {} has total of {} certificates, {} unique, from {} sources", request.getName(),
                            foundCertsCount.get(), uniqueCerts.size(), targets.size());
            history.setStatus(failed ? DiscoveryStatus.FAILED : DiscoveryStatus.COMPLETED);
            history
                    .setMeta(AttributeDefinitionUtils
                            .serialize(
                                    getDiscoveryMetadata(targets.size(), successUrlCount.get(), failedUrlCount.get())));
            discoveryHistoryService.setHistory(history);
            logger.info("Discovery Completed. Name of the discovery is {}", request.getName());
        }
    }

    /**
     * Waits for the batch in flight, then clears it so the next can be submitted.
     *
     * <p>
     * This wait is the scan's only backpressure: targets are enumerated by index rather than materialised, so nothing
     * else bounds submission and a large range would otherwise hand millions of tasks to the executor at once.
     */
    private void awaitBatch(List<Future<?>> futures, String discoveryName)
            throws ExecutionException, InterruptedException {
        logger.debug("Waiting for {} URL discovery tasks for discovery {}", futures.size(), discoveryName);
        for (Future<?> future : futures) {
            future.get();
        }
        logger.debug("{} URL discovery tasks for discovery {} finished", futures.size(), discoveryName);
        futures.clear();
    }

    private void processCertificatesForUrl(String url, Long historyId, Set<String> uniqueCerts,
            AtomicLong foundCertsCount)
            throws IOException, NoSuchAlgorithmException, KeyManagementException, CertificateEncodingException {
        ConnectionResponse connection = connectionService.getCertificates(url);
        logger.debug("Connection to the url success. Certificates obtained");
        X509Certificate[] certificates = connection.getCertificates();
        for (X509Certificate certificate : certificates) {
            byte[] encoded = certificate.getEncoded();
            foundCertsCount.incrementAndGet(); // + to all certificates count
            // The run's only duplicate check, and a sufficient one: a v1 run executes in one process, the history row
            // is new for each run, and add() lets exactly one of the threads that find a certificate store it.
            if (uniqueCerts.add(seenKey(encoded))) {
                createCertificateEntry(Base64.getEncoder().encodeToString(encoded), historyId, url);
            }
        }
    }

    /**
     * What the run remembers of each certificate it stores: a digest of the encoding, 64 characters whatever the
     * certificate's size. The run holds one per unique certificate until it ends, and a post-quantum certificate runs
     * to several kilobytes, tens with SLH-DSA, so remembering the content itself would cost heap in proportion.
     */
    // Package-private for its test.
    static String seenKey(byte[] encoded) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(encoded));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("Every Java platform provides SHA-256", e);
        }
    }

    private void createCertificateEntry(String base64Content, Long discoveryId, String discoverySource) {
        Certificate cert = new Certificate();
        cert.setDiscoveryId(discoveryId);
        cert.setMeta(AttributeDefinitionUtils.serialize(getCertificateMetadata(discoverySource)));
        cert.setBase64Content(base64Content);
        cert.setUuid(UUID.randomUUID().toString());
        certificateRepository.save(cert);
    }

    private List<MetadataAttributeV2> getDiscoveryMetadata(long totalUrls, long successUrls, long failedUrls) {
        List<MetadataAttributeV2> attributes = new ArrayList<>();

        // Total URL
        MetadataAttributeV2 totalAttribute = new MetadataAttributeV2();
        totalAttribute.setName("totalUrls");
        totalAttribute.setUuid("872ca286-601f-11ed-9b6a-0242ac120002");
        totalAttribute.setContentType(AttributeContentType.INTEGER);
        totalAttribute.setType(AttributeType.META);
        totalAttribute.setDescription("Total number of URLs for the discovery");

        MetadataAttributeProperties totalAttributeProperties = new MetadataAttributeProperties();
        totalAttributeProperties.setLabel("Total URLs");
        totalAttributeProperties.setVisible(true);

        totalAttribute.setProperties(totalAttributeProperties);
        totalAttribute.setContent(reportableCount(totalUrls));
        attributes.add(totalAttribute);

        // Success URL
        MetadataAttributeV2 successAttribute = new MetadataAttributeV2();
        successAttribute.setName("successUrls");
        successAttribute.setUuid("872ca600-601f-11ed-9b6a-0242ac120002");
        successAttribute.setContentType(AttributeContentType.INTEGER);
        successAttribute.setType(AttributeType.META);
        successAttribute.setDescription("Successful certificate discovery URLs");

        MetadataAttributeProperties successAttributeProperties = new MetadataAttributeProperties();
        successAttributeProperties.setLabel("No Of Success URLs");
        successAttributeProperties.setVisible(true);

        successAttribute.setProperties(successAttributeProperties);
        successAttribute.setContent(reportableCount(successUrls));
        attributes.add(successAttribute);

        // Failed URL
        MetadataAttributeV2 failedAttribute = new MetadataAttributeV2();
        failedAttribute.setName("failedUrls");
        failedAttribute.setUuid("872ca7ea-601f-11ed-9b6a-0242ac120002");
        failedAttribute.setContentType(AttributeContentType.INTEGER);
        failedAttribute.setType(AttributeType.META);
        failedAttribute.setDescription("Failed certificate discovery URLs");

        MetadataAttributeProperties failedAttributeProperties = new MetadataAttributeProperties();
        failedAttributeProperties.setLabel("No Of Failed URLs");
        failedAttributeProperties.setVisible(true);

        failedAttribute.setProperties(failedAttributeProperties);
        failedAttribute.setContent(reportableCount(failedUrls));
        attributes.add(failedAttribute);

        return attributes;
    }

    /**
     * These counts are longs -- a /16 on all ports is 4.29 billion targets -- but the attributes have been INTEGER
     * since v1 and their type is part of that wire shape, so the numeric value is clamped while the reference keeps the
     * exact figure.
     */
    // Package-private for the boundary test: the clamp is deliberately lossy and no reachable scan exercises it.
    static List<com.otilm.api.model.common.attribute.v2.content.BaseAttributeContentV2<?>> reportableCount(long value) {
        return List.of(new IntegerAttributeContentV2(Long.toString(value), (int) Math.min(value, Integer.MAX_VALUE)));
    }

    private List<MetadataAttributeV2> getCertificateMetadata(String discoverySource) {
        List<MetadataAttributeV2> attributes = new ArrayList<>();

        // Total URL
        MetadataAttributeV2 attribute = new MetadataAttributeV2();
        attribute.setName("discoverySource");
        attribute.setUuid("000043aa-6022-11ed-9b6a-0242ac120002");
        attribute.setContentType(AttributeContentType.STRING);
        attribute.setType(AttributeType.META);
        attribute.setDescription("Source from where the certificate is discovered");

        MetadataAttributeProperties attributeProperties = new MetadataAttributeProperties();
        attributeProperties.setLabel("Discovery Source");
        attributeProperties.setVisible(true);
        attributeProperties.setGlobal(true);

        attribute.setProperties(attributeProperties);
        attribute.setContent(List.of(new StringAttributeContentV2(discoverySource, discoverySource)));
        attributes.add(attribute);

        return attributes;
    }

    private List<MetadataAttributeV2> getReasonMeta(String exception) {
        List<MetadataAttributeV2> attributes = new ArrayList<>();

        // Exception Reason
        MetadataAttributeV2 attribute = new MetadataAttributeV2();
        attribute.setName("reason");
        attribute.setUuid("abc0412a-60f6-11ed-9b6a-0242ac120002");
        attribute.setContentType(AttributeContentType.STRING);
        attribute.setType(AttributeType.META);
        attribute.setDescription("Reason for failure");

        MetadataAttributeProperties attributeProperties = new MetadataAttributeProperties();
        attributeProperties.setLabel("Reason");
        attributeProperties.setVisible(true);

        attribute.setProperties(attributeProperties);
        attribute.setContent(List.of(new StringAttributeContentV2(exception)));
        attributes.add(attribute);

        return attributes;
    }

}
