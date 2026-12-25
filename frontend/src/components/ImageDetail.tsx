/**
 * Attestation detail view for a single container image tag.
 *
 * Data flow:
 * 1. Fetches OCI referrers via `/api/referrers/{repo}/{digest}` — these come from the
 *    `sha256-<digest>` attestation index tag in the Nexus OCI registry (since Nexus
 *    does not support the OCI Referrers API, we read the image index at that tag).
 * 2. Fetches decoded attestation payloads via `/api/attestations/{repo}/{digest}` —
 *    the backend pulls each sigstore bundle blob, extracts the DSSE envelope payload,
 *    and parses the Fulcio signing certificate from `verificationMaterial.certificate`.
 * 3. Fetches the Rekor UI URL from `/api/config` for linking to transparency log entries.
 *
 * Tabs:
 * - OCI Referrers: raw referrer list from the attestation index
 * - SLSA Provenance: decoded SLSA v0.2 provenance attestations (TaskRun + PipelineRun)
 * - Dependency Signatures: custom dependency signature verification report
 *
 * Signature verification is done per-attestation inline (not globally) — each attestation
 * has a clickable "Unverified" pill that triggers cosign verify-attestation on the backend.
 */
import { useState, useEffect } from 'react';
import {
  Breadcrumb,
  BreadcrumbItem,
  Card,
  CardBody,
  CardTitle,
  DescriptionList,
  DescriptionListGroup,
  DescriptionListTerm,
  DescriptionListDescription,
  Label,
  Spinner,
  Alert,
  Tabs,
  Tab,
  TabTitleText,
  Split,
  SplitItem,
  Title,
} from '@patternfly/react-core';
import {
  SecurityIcon,
} from '@patternfly/react-icons';
import type { ImageInfo, TagInfo, ReferrerInfo, AttestationDetail } from '../types';
import { ReferrerList } from './ReferrerList';
import { AttestationView } from './AttestationView';
import { DependencyReportView } from './DependencyReportView';
import { SbomView } from './SbomView';
import { CosignSignatureView } from './CosignSignatureView';

interface Props {
  image: ImageInfo;
  tag: TagInfo;
  onBack: () => void;
}

export function ImageDetail({ image, tag, onBack }: Props) {
  const [referrers, setReferrers] = useState<ReferrerInfo[]>([]);
  const [attestations, setAttestations] = useState<AttestationDetail[]>([]);
  const [loadingReferrers, setLoadingReferrers] = useState(true);
  const [loadingAttestations, setLoadingAttestations] = useState(true);
  const [error, setError] = useState<string | null>(null);
  const [activeTab, setActiveTab] = useState<string | number>(0);
  const [rekorUiUrl, setRekorUiUrl] = useState('');
  const [tpaUiUrl, setTpaUiUrl] = useState('');

  const repoName = image.repository.replace(/^oci\//, '');
  const digestHash = tag.digest.replace('sha256:', '');

  useEffect(() => {
    fetch('/api/config')
      .then((res) => res.json())
      .then((data) => {
        if (data.rekorUiUrl) setRekorUiUrl(data.rekorUiUrl);
        if (data.tpaUiUrl) setTpaUiUrl(data.tpaUiUrl);
      })
      .catch(() => {});
    fetch(`/api/referrers/${repoName}/${digestHash}`)
      .then((res) => res.json())
      .then((data: ReferrerInfo[]) => {
        setReferrers(data);
        setLoadingReferrers(false);
      })
      .catch((err) => {
        setError(err.message);
        setLoadingReferrers(false);
      });

    fetch(`/api/attestations/${repoName}/${digestHash}`)
      .then((res) => res.json())
      .then((data: AttestationDetail[]) => {
        setAttestations(data);
        setLoadingAttestations(false);
      })
      .catch((err) => {
        setError(err.message);
        setLoadingAttestations(false);
      });
  }, [repoName, digestHash]);

  const cosignSignatures = attestations.filter(
    (a) => a.summary.predicateType.includes('sigstore.dev/cosign/sign')
  );
  const slsaAttestations = attestations.filter(
    (a) => a.summary.predicateType.includes('slsa.dev/provenance')
  );
  const sbomAttestations = attestations.filter(
    (a) => a.summary.predicateType.includes('cyclonedx.org/bom') || a.summary.predicateType.includes('spdx.dev/Document')
  );
  const depSigAttestations = attestations.filter(
    (a) => a.summary.predicateType.includes('dependency-signatures')
  );

  return (
    <>
      <Breadcrumb style={{ marginBottom: '16px' }}>
        <BreadcrumbItem to="#" onClick={onBack}>Container Images</BreadcrumbItem>
        <BreadcrumbItem isActive>{image.repository}</BreadcrumbItem>
      </Breadcrumb>

      <Title headingLevel="h1" size="2xl" style={{ marginBottom: '16px' }}>
        <Split hasGutter>
          <SplitItem>
            <SecurityIcon style={{ marginRight: '8px', color: '#6a6e73' }} />
          </SplitItem>
          <SplitItem isFilled>
            {image.repository}
            <Label isCompact color="blue" style={{ marginLeft: '12px' }}>
              {tag.name}
            </Label>
            {tag.created && (
              <Label isCompact color="grey" style={{ marginLeft: '8px' }}>
                {new Date(tag.created).toLocaleString(undefined, {
                  year: 'numeric', month: 'short', day: 'numeric',
                  hour: '2-digit', minute: '2-digit',
                })}
              </Label>
            )}
          </SplitItem>
        </Split>
      </Title>

      <Card style={{ marginBottom: '16px' }}>
        <CardTitle>Image Details</CardTitle>
        <CardBody>
          <DescriptionList isHorizontal>
            <DescriptionListGroup>
              <DescriptionListTerm>Registry</DescriptionListTerm>
              <DescriptionListDescription>{image.registry}</DescriptionListDescription>
            </DescriptionListGroup>
            <DescriptionListGroup>
              <DescriptionListTerm>Repository</DescriptionListTerm>
              <DescriptionListDescription>{image.repository}</DescriptionListDescription>
            </DescriptionListGroup>
            <DescriptionListGroup>
              <DescriptionListTerm>Tag</DescriptionListTerm>
              <DescriptionListDescription>{tag.name}</DescriptionListDescription>
            </DescriptionListGroup>
            <DescriptionListGroup>
              <DescriptionListTerm>Digest</DescriptionListTerm>
              <DescriptionListDescription>
                <code style={{ fontSize: '12px' }}>{tag.digest}</code>
              </DescriptionListDescription>
            </DescriptionListGroup>
            <DescriptionListGroup>
              <DescriptionListTerm>OCI Referrers</DescriptionListTerm>
              <DescriptionListDescription>
                {loadingReferrers ? (
                  <Spinner size="sm" />
                ) : (
                  <Label color={referrers.length > 0 ? 'green' : 'grey'}>
                    {referrers.length} referrer{referrers.length !== 1 ? 's' : ''}
                  </Label>
                )}
              </DescriptionListDescription>
            </DescriptionListGroup>
            <DescriptionListGroup>
              <DescriptionListTerm>Attestations</DescriptionListTerm>
              <DescriptionListDescription>
                {loadingAttestations ? (
                  <Spinner size="sm" />
                ) : (
                  <Label color={attestations.length > 0 ? 'green' : 'grey'}>
                    {slsaAttestations.length + sbomAttestations.length + depSigAttestations.length} attestation{(slsaAttestations.length + sbomAttestations.length + depSigAttestations.length) !== 1 ? 's' : ''}, {cosignSignatures.length} signature{cosignSignatures.length !== 1 ? 's' : ''}
                  </Label>
                )}
              </DescriptionListDescription>
            </DescriptionListGroup>
          </DescriptionList>
        </CardBody>
      </Card>


      {error && (
        <Alert variant="danger" title="Error loading data" style={{ marginBottom: '16px' }}>
          {error}
        </Alert>
      )}

      <Card>
        <CardBody>
          <Tabs activeKey={activeTab} onSelect={(_e, key) => setActiveTab(key)}>
            <Tab
              eventKey={0}
              title={
                <TabTitleText>
                  OCI Referrers{' '}
                  <Label isCompact color="blue">{referrers.length}</Label>
                </TabTitleText>
              }
            >
              {loadingReferrers ? (
                <Spinner aria-label="Loading referrers" style={{ margin: '24px' }} />
              ) : (
                <ReferrerList referrers={referrers} repository={image.repository} digest={tag.digest} />
              )}
            </Tab>
            <Tab
              eventKey={1}
              title={
                <TabTitleText>
                  Cosign Signature{' '}
                  <Label isCompact color="blue">{cosignSignatures.length}</Label>
                </TabTitleText>
              }
            >
              {loadingAttestations ? (
                <Spinner aria-label="Loading" style={{ margin: '24px' }} />
              ) : (
                <CosignSignatureView attestations={cosignSignatures} repoName={repoName} digestHash={digestHash} rekorUiUrl={rekorUiUrl} />
              )}
            </Tab>
            <Tab
              eventKey={2}
              title={
                <TabTitleText>
                  SLSA Provenance{' '}
                  <Label isCompact color="green">{slsaAttestations.length}</Label>
                </TabTitleText>
              }
            >
              {loadingAttestations ? (
                <Spinner aria-label="Loading" style={{ margin: '24px' }} />
              ) : (
                <AttestationView attestations={slsaAttestations} repoName={repoName} digestHash={digestHash} rekorUiUrl={rekorUiUrl} />
              )}
            </Tab>
            <Tab
              eventKey={3}
              title={
                <TabTitleText>
                  SBOM{' '}
                  <Label isCompact color="purple">{sbomAttestations.length}</Label>
                </TabTitleText>
              }
            >
              {loadingAttestations ? (
                <Spinner aria-label="Loading" style={{ margin: '24px' }} />
              ) : (
                <SbomView attestations={sbomAttestations} repoName={repoName} digestHash={digestHash} rekorUiUrl={rekorUiUrl} tpaUiUrl={tpaUiUrl} />
              )}
            </Tab>
            <Tab
              eventKey={4}
              title={
                <TabTitleText>
                  Dependency Signatures{' '}
                  <Label isCompact color="orange">{depSigAttestations.length}</Label>
                </TabTitleText>
              }
            >
              {loadingAttestations ? (
                <Spinner aria-label="Loading" style={{ margin: '24px' }} />
              ) : (
                <DependencyReportView attestations={depSigAttestations} repoName={repoName} digestHash={digestHash} rekorUiUrl={rekorUiUrl} />
              )}
            </Tab>
          </Tabs>
        </CardBody>
      </Card>
    </>
  );
}
