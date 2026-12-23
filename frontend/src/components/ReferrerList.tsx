/**
 * Displays raw OCI referrers for a container image.
 *
 * Referrers are fetched from the `sha256-<digest>` attestation index tag in the
 * OCI registry. Each referrer is a sigstore bundle manifest containing an attestation
 * or signature. The table shows:
 * - Type: derived from the `dev.sigstore.bundle.predicateType` annotation
 * - Digest: manifest digest of the referrer
 * - Predicate Type: the full in-toto predicate type URI
 * - Size: manifest size in bytes
 *
 * Clicking a row fetches and displays the decoded payload (the in-toto statement
 * extracted from the sigstore bundle's DSSE envelope) as an interactive JSON tree.
 */
import {
  Button,
  Label,
  Spinner,
} from '@patternfly/react-core';
import {
  Table,
  Thead,
  Tr,
  Th,
  Tbody,
  Td,
} from '@patternfly/react-table';
import { useState } from 'react';
import type { ReferrerInfo } from '../types';
import { JsonTreeView } from './JsonTreeView';

interface Props {
  referrers: ReferrerInfo[];
  repository: string;
  digest: string;
}

function referrerTypeLabel(ref: ReferrerInfo): { text: string; color: 'blue' | 'green' | 'orange' | 'purple' | 'grey' } {
  const predType = ref.annotations?.['dev.sigstore.bundle.predicateType'] ?? '';
  if (predType.includes('slsa.dev/provenance')) return { text: 'SLSA Provenance', color: 'green' };
  if (predType.includes('dependency-signatures')) return { text: 'Dependency Signatures', color: 'orange' };
  if (predType.includes('cyclonedx.org/bom')) return { text: 'SBOM (CycloneDX)', color: 'purple' };
  if (predType.includes('spdx.dev/Document')) return { text: 'SBOM (SPDX)', color: 'purple' };
  if (predType.includes('cosign/sign') || predType.includes('sigstore.dev/cosign')) return { text: 'Cosign Signature', color: 'blue' };
  if (ref.artifactType.includes('sigstore')) return { text: 'Sigstore Bundle', color: 'purple' };
  if (ref.artifactType.includes('empty')) return { text: 'Signature', color: 'grey' };
  return { text: predType || ref.artifactType || 'Unknown', color: 'grey' };
}

function shortDigest(digest: string): string {
  const parts = digest.split(':');
  return parts.length > 1 ? parts[1].substring(0, 12) : digest.substring(0, 12);
}

export function ReferrerList({ referrers, repository, digest }: Props) {
  const [expandedReferrer, setExpandedReferrer] = useState<string | null>(null);
  const [payloadCache, setPayloadCache] = useState<Record<string, unknown>>({});
  const [loadingPayload, setLoadingPayload] = useState<string | null>(null);
  const [showLargePayload, setShowLargePayload] = useState<Record<string, boolean>>({});

  if (referrers.length === 0) {
    return <p style={{ padding: '16px', color: '#6a6e73' }}>No OCI referrers found for this image.</p>;
  }

  const repoName = repository.replace(/^oci\//, '');
  const digestHash = digest.replace('sha256:', '');

  const handleToggle = async (referrerDigest: string) => {
    if (expandedReferrer === referrerDigest) {
      setExpandedReferrer(null);
      return;
    }

    setExpandedReferrer(referrerDigest);

    if (!payloadCache[referrerDigest]) {
      const refHash = referrerDigest.replace('sha256:', '');
      setLoadingPayload(referrerDigest);
      try {
        const res = await fetch(`/api/referrers/${repoName}/${digestHash}/payload/${refHash}`);
        if (res.ok) {
          const data = await res.json();
          setPayloadCache((prev) => ({ ...prev, [referrerDigest]: data }));
        }
      } catch (err) {
        // ignore
      }
      setLoadingPayload(null);
    }
  };

  return (
    <Table aria-label="OCI Referrers" variant="compact" style={{ marginTop: '16px' }}>
      <Thead>
        <Tr>
          <Th>Type</Th>
          <Th>Digest</Th>
          <Th>Predicate Type</Th>
          <Th>Size</Th>
        </Tr>
      </Thead>
      <Tbody>
        {referrers.map((ref) => {
          const label = referrerTypeLabel(ref);
          const isExpanded = expandedReferrer === ref.digest;

          return (
            <>
              <Tr
                key={ref.digest}
                isClickable
                onRowClick={() => handleToggle(ref.digest)}
                style={{ cursor: 'pointer' }}
              >
                <Td dataLabel="Type">
                  <Label color={label.color} isCompact>{label.text}</Label>
                </Td>
                <Td dataLabel="Digest">
                  <code style={{ fontSize: '12px' }}>{shortDigest(ref.digest)}</code>
                </Td>
                <Td dataLabel="Predicate Type">
                  <span style={{ fontSize: '12px', color: '#6a6e73' }}>
                    {ref.annotations?.['dev.sigstore.bundle.predicateType'] || '-'}
                  </span>
                </Td>
                <Td dataLabel="Size">{ref.size} B</Td>
              </Tr>
              {isExpanded && (
                <Tr key={`${ref.digest}-detail`}>
                  <Td colSpan={4}>
                    {loadingPayload === ref.digest ? (
                      <Spinner size="md" aria-label="Loading payload" style={{ margin: '16px' }} />
                    ) : payloadCache[ref.digest] ? (
                      (() => {
                        const predType = ref.annotations?.['dev.sigstore.bundle.predicateType'] ?? '';
                        const isSbom = predType.includes('cyclonedx.org/bom') || predType.includes('spdx.dev/Document');
                        if (isSbom && !showLargePayload[ref.digest]) {
                          return (
                            <div style={{ margin: '16px' }}>
                              <Button
                                variant="secondary"
                                size="sm"
                                onClick={() => setShowLargePayload((prev) => ({ ...prev, [ref.digest]: true }))}
                              >
                                Render raw attestation (large payload)
                              </Button>
                            </div>
                          );
                        }
                        return (
                          <div style={{ maxHeight: '500px', overflow: 'auto', margin: '8px 0' }}>
                            <JsonTreeView data={payloadCache[ref.digest]} />
                          </div>
                        );
                      })()
                    ) : (
                      <p style={{ padding: '8px', color: '#6a6e73' }}>Could not load payload.</p>
                    )}
                  </Td>
                </Tr>
              )}
            </>
          );
        })}
      </Tbody>
    </Table>
  );
}
