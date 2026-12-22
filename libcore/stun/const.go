// Copyright 2016 Cong Ding
//
// Licensed under the Apache License, Version 2.0 (the "License");
// you may not use this file except in compliance with the License.
// You may obtain a copy of the License at
//
//      http://www.apache.org/licenses/LICENSE-2.0
//
// Unless required by applicable law or agreed to in writing, software
// distributed under the License is distributed on an "AS IS" BASIS,
// WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
// See the License for the specific language governing permissions and
// limitations under the License.

package stun

// Default server address and client name.
const (
	DefaultServerAddr   = "stun.ekiga.net:3478"
	DefaultSoftwareName = "StunClient"
)

const (
	magicCookie = 0x2112A442
	fingerprint = 0x5354554e
)

// NATType is the type of NAT described by int.
type NATType int

// NAT behavior type
type BehaviorType int

type NATBehavior struct {
	MappingType   BehaviorType
	FilteringType BehaviorType
}

// NAT types.
const (
	NATError NATType = iota
	NATUnknown
	NATNone
	NATBlocked
	NATFull
	NATSymmetric
	NATRestricted
	NATPortRestricted
	SymmetricUDPFirewall
)

const (
	BehaviorTypeUnknown BehaviorType = iota
	BehaviorTypeEndpoint
	BehaviorTypeAddr
	BehaviorTypeAddrAndPort
)

var natStr map[NATType]string
var natBehaviorTypeStr map[BehaviorType]string
var natNormalTypeStr map[NATBehavior]string

func init() {
	natStr = map[NATType]string{
		NATError:             "Test failed",
		NATUnknown:           "Unexpected response from the STUN server",
		NATBlocked:           "UDP is blocked",
		NATFull:              "Full cone NAT",
		NATSymmetric:         "Symmetric NAT",
		NATRestricted:        "Restricted NAT",
		NATPortRestricted:    "Port restricted NAT",
		NATNone:              "Not behind a NAT",
		SymmetricUDPFirewall: "Symmetric UDP firewall",
	}

	natBehaviorTypeStr = map[BehaviorType]string{
		BehaviorTypeEndpoint:    "EndpointIndependent",
		BehaviorTypeAddr:        "AddressDependent",
		BehaviorTypeAddrAndPort: "AddressAndPortDependent",
	}

	// Defined in RFC 3489
	natNormalTypeStr = map[NATBehavior]string{
		NATBehavior{BehaviorTypeEndpoint, BehaviorTypeEndpoint}:       "Full cone NAT",
		NATBehavior{BehaviorTypeEndpoint, BehaviorTypeAddr}:           "Restricted cone NAT",
		NATBehavior{BehaviorTypeEndpoint, BehaviorTypeAddrAndPort}:    "Port Restricted cone NAT",
		NATBehavior{BehaviorTypeAddrAndPort, BehaviorTypeAddrAndPort}: "Symmetric NAT",
	}
}

func (nat NATType) String() string {
	if s, ok := natStr[nat]; ok {
		return s
	}
	return "Unknown"
}

func (natBhType BehaviorType) String() string {
	if s, ok := natBehaviorTypeStr[natBhType]; ok {
		return s
	}
	return "Unknown"
}

func (natBehavior NATBehavior) NormalType() string {
	if s, ok := natNormalTypeStr[natBehavior]; ok {
		return s
	}
	return "Undefined"
}

const (
	attributeFamilyIPv4 = 0x01
	attributeFamilyIPV6 = 0x02
)

const (
	attributeMappedAddress       = 0x0001
	attributeChangeRequest       = 0x0003
	attributeChangedAddress      = 0x0005
	attributeXorMappedAddress    = 0x0020
	attributeXorMappedAddressExp = 0x8020
	attributeSoftware            = 0x8022
	attributeFingerprint         = 0x8028
	attributeOtherAddress        = 0x802c
)

const (
	typeBindingRequest  = 0x0001
	typeBindingResponse = 0x0101
)
