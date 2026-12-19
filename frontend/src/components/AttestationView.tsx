/**
 * Table view for SLSA provenance attestations with per-row signature verification.
 *
 * Displays attestations in a compact table with columns: Build Type (TaskRun/PipelineRun),
 * Date, Signer (from the Fulcio certificate SAN), and a verification status pill.
 *
 * Clicking a row expands it to show the full predicate type, certificate details
 * (identity, OIDC issuer), and the raw in-toto statement as an interactive JSON tree.
 *
 * Signature verification:
 * - Initial state: grey "Unverified" pill — certificate identity is extracted from the
 *   sigstore bundle but NOT cryptographically verified.
 * - Clicking the pill calls `POST /api/verify/{repo}/{digest}?type=slsaprovenance`,
 *   which runs `cosign verify-attestation` on the backend to check the signature,
 *   certificate chain (via TUF root), and Rekor transparency log entry.
 * - After verification: green "Verified" pill, with the Rekor log index shown as a
 *   link to the Rekor search UI.
 */
import { useState, useCallback } from 'react';
import {
  Label,
  DescriptionList,
  DescriptionListGroup,
  DescriptionListTerm,
  DescriptionListDescription,
  Spinner,
  Tooltip,
} from '@patternfly/react-core';
import {
  Table,
  Thead,
  Tr,
  Th,
  Tbody,
  Td,
} from '@patternfly/react-table';
import {
  CheckCircleIcon,
  QuestionCircleIcon,
  ExclamationCircleIcon,
} from '@patternfly/react-icons';
import type { AttestationDetail, VerificationResult } from '../types';
import { JsonTreeView } from './JsonTreeView';

interface Props {
  attestations: AttestationDetail[];
  repoName?: string;
  digestHash?: string;
  rekorUiUrl?: string;
}

function buildTypeShortName(buildType?: string): string {
  if (!buildType) return '-';
  if (buildType.includes('PipelineRun')) return 'PipelineRun';
  if (buildType.includes('TaskRun')) return 'TaskRun';
  return buildType;
}

function cosignPredicateType(predicateType: string): string {
  if (predicateType.includes('slsa.dev/provenance')) return 'slsaprovenance';
  return predicateType;
}

export function AttestationView({ attestations, repoName, digestHash, rekorUiUrl }: Props) {
  const [expandedIdx, setExpandedIdx] = useState<number | null>(null);
  const [verifyState, setVerifyState] = useState<Record<number, 'idle' | 'verifying' | 'done'>>({});
  const [verifyResults, setVerifyResults] = useState<Record<number, VerificationResult>>({});

  const handleVerify = useCallback(async (idx: number, predicateType: string) => {
    if (!repoName || !digestHash) return;
    setVerifyState((prev) => ({ ...prev, [idx]: 'verifying' }));

    try {
      const type = cosignPredicateType(predicateType);
      const res = await fetch(`/api/verify/${repoName}/${digestHash}?type=${encodeURIComponent(type)}`, {
        method: 'POST',
      });
      if (res.ok) {
        const result = await res.json();
        setVerifyResults((prev) => ({ ...prev, [idx]: result }));
      } else {
        setVerifyResults((prev) => ({
          ...prev,
          [idx]: { verified: false, certificateIdentity: null, certificateOidcIssuer: null, rekorLogIndex: null, error: `HTTP ${res.status}` },
        }));
      }
    } catch (err) {
      setVerifyResults((prev) => ({
        ...prev,
        [idx]: { verified: false, certificateIdentity: null, certificateOidcIssuer: null, rekorLogIndex: null, error: String(err) },
      }));
    }
    setVerifyState((prev) => ({ ...prev, [idx]: 'done' }));
  }, [repoName, digestHash]);

  if (attestations.length === 0) {
    return <p style={{ padding: '16px', color: '#6a6e73' }}>No attestations of this type found.</p>;
  }

  return (
    <div style={{ marginTop: '16px' }}>
      <Table aria-label="SLSA Provenance attestations" variant="compact">
        <Thead>
          <Tr>
            <Th>Build Type</Th>
            <Th>Date</Th>
            <Th>Signer</Th>
            <Th>Status</Th>
          </Tr>
        </Thead>
        <Tbody>
          {attestations.map((att, idx) => {
            const summary = att.summary;
            const vState = verifyState[idx] ?? 'idle';
            const vResult = verifyResults[idx];
            const isExpanded = expandedIdx === idx;

            return (
              <>
                <Tr
                  key={idx}
                  isClickable
                  onRowClick={() => setExpandedIdx(isExpanded ? null : idx)}
                  style={{ cursor: 'pointer' }}
                >
                  <Td dataLabel="Build Type">
                    <Label color="blue" isCompact>{buildTypeShortName(summary.buildType)}</Label>
                  </Td>
                  <Td dataLabel="Date">
                    <span style={{ fontSize: '13px' }}>{summary.date || '-'}</span>
                  </Td>
                  <Td dataLabel="Signer">
                    <code style={{ fontSize: '12px' }}>{summary.signer}</code>
                  </Td>
                  <Td dataLabel="Status">
                    {vState === 'done' && vResult?.verified ? (
                      <Label color="green" icon={<CheckCircleIcon />} isCompact>Verified</Label>
                    ) : vState === 'done' && vResult ? (
                      <Label color="red" icon={<ExclamationCircleIcon />} isCompact>{vResult.error || 'Failed'}</Label>
                    ) : (
                      <Label color="grey" icon={<QuestionCircleIcon />} isCompact>Unverified</Label>
                    )}
                  </Td>
                </Tr>
                {isExpanded && (
                  <Tr key={`${idx}-detail`}>
                    <Td colSpan={4}>
                      <DescriptionList isHorizontal style={{ margin: '8px 0' }}>
                        <DescriptionListGroup>
                          <DescriptionListTerm>Predicate Type</DescriptionListTerm>
                          <DescriptionListDescription>{summary.predicateType}</DescriptionListDescription>
                        </DescriptionListGroup>
                        {(summary.verification?.certificateIdentity || summary.verification?.certificateOidcIssuer) && (
                          <DescriptionListGroup>
                            <DescriptionListTerm>Certificate</DescriptionListTerm>
                            <DescriptionListDescription>
                              {summary.verification.certificateIdentity && (
                                <div style={{ fontSize: '13px' }}>
                                  <strong>Identity:</strong> <code>{summary.verification.certificateIdentity}</code>
                                </div>
                              )}
                              {summary.verification.certificateOidcIssuer && (
                                <div style={{ fontSize: '13px' }}>
                                  <strong>OIDC Issuer:</strong> <code>{summary.verification.certificateOidcIssuer}</code>
                                </div>
                              )}
                              {vState === 'done' && vResult?.verified && (vResult.rekorLogIndex ?? summary.verification.rekorLogIndex) && (
                                <div style={{ fontSize: '13px' }}>
                                  <strong>Rekor Log Index:</strong>{' '}
                                  {rekorUiUrl ? (
                                    <a href={`${rekorUiUrl}/?logIndex=${vResult.rekorLogIndex ?? summary.verification.rekorLogIndex}`} target="_blank" rel="noopener noreferrer">
                                      {vResult.rekorLogIndex ?? summary.verification.rekorLogIndex}
                                    </a>
                                  ) : (
                                    <code>{vResult.rekorLogIndex ?? summary.verification.rekorLogIndex}</code>
                                  )}
                                </div>
                              )}
                            </DescriptionListDescription>
                          </DescriptionListGroup>
                        )}
                        <DescriptionListGroup>
                          <DescriptionListTerm>Signature</DescriptionListTerm>
                          <DescriptionListDescription>
                            {vState === 'verifying' ? (
                              <Spinner size="md" aria-label="Verifying" />
                            ) : vState === 'done' && vResult ? (
                              vResult.verified ? (
                                <Label color="green" icon={<CheckCircleIcon />}>Verified</Label>
                              ) : (
                                <Label color="red" icon={<ExclamationCircleIcon />}>
                                  {vResult.error || 'Verification failed'}
                                </Label>
                              )
                            ) : (
                              <Tooltip content="Extracted from bundle only. Click to cryptographically verify with cosign." maxWidth="320px">
                                <Label
                                  color="grey"
                                  icon={<QuestionCircleIcon />}
                                  onClick={() => handleVerify(idx, summary.predicateType)}
                                  style={{ cursor: 'pointer' }}
                                >
                                  Unverified
                                </Label>
                              </Tooltip>
                            )}
                          </DescriptionListDescription>
                        </DescriptionListGroup>
                      </DescriptionList>
                      <div style={{ maxHeight: '500px', overflow: 'auto' }}>
                        <JsonTreeView data={att.payload} />
                      </div>
                    </Td>
                  </Tr>
                )}
              </>
            );
          })}
        </Tbody>
      </Table>
    </div>
  );
}
